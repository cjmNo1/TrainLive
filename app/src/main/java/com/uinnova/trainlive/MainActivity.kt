package com.uinnova.trainlive

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.uinnova.trainlive.capture.ScreenReaderService
import com.uinnova.trainlive.capture.TripNotificationListener
import com.uinnova.trainlive.data.CalendarRepository
import com.uinnova.trainlive.data.SceneSwitch
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripKind
import com.uinnova.trainlive.data.TripPrefs
import com.uinnova.trainlive.data.TripStore
import com.uinnova.trainlive.notification.LiveCapsule
import com.uinnova.trainlive.scheduler.TripAlarmScheduler
import com.uinnova.trainlive.util.TripParser

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var tripText: TextView
    private lateinit var startButton: Button
    private lateinit var a11yButton: Button
    private lateinit var notifListenerButton: Button
    private lateinit var exactAlarmButton: Button
    private lateinit var sceneSwitches: Map<TripKind, Switch>
    /** 避免初始化时触发开关监听导致重复重排闹钟 */
    private var switchesInitializing = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        TripStore.init(applicationContext)

        statusText = findViewById(R.id.status_text)
        tripText = findViewById(R.id.trip_text)
        startButton = findViewById(R.id.start_button)
        a11yButton = findViewById(R.id.btn_a11y)
        notifListenerButton = findViewById(R.id.btn_notif_listener)
        exactAlarmButton = findViewById(R.id.btn_exact_alarm)

        sceneSwitches = mapOf(
            TripKind.TRAIN to findViewById(R.id.switch_train),
            TripKind.FLIGHT to findViewById(R.id.switch_flight),
        )
        // 先恢复上次的开关状态，再挂监听
        sceneSwitches.forEach { (kind, sw) -> sw.isChecked = SceneSwitch.isEnabled(kind, this) }
        switchesInitializing = false
        val switchListener = CompoundButton.OnCheckedChangeListener { button, checked ->
            if (switchesInitializing) return@OnCheckedChangeListener
            val kind = sceneSwitches.entries.first { it.value === button }.key
            SceneSwitch.setEnabled(kind, checked, this)
            // 开关变化后重排闹钟：关掉的场景不再唤醒
            TripAlarmScheduler.rescheduleAll(this)
            Toast.makeText(this, "${kind.label}提醒已${if (checked) "开启" else "关闭"}", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        sceneSwitches.values.forEach { it.setOnCheckedChangeListener(switchListener) }

        startButton.setOnClickListener { onStartClicked() }
        a11yButton.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        notifListenerButton.setOnClickListener {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            } else {
                Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            }
            startActivity(intent)
        }
        exactAlarmButton.setOnClickListener { onExactAlarmClicked() }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        // 覆盖安装/进程被杀后，之前注册的闹钟可能丢失、服务也可能没在跑。
        // 回到 App 时主动重排闹钟并拉起窗口内的服务，避免「打开 App 却没实况」。
        // 不再用 canScheduleExact 做前置判断：没有精确闹钟权限时 setAlarm 会自动
        // 降级成宽松闹钟，但「窗口内立刻拉起服务」这条不能被一起跳过。
        TripAlarmScheduler.rescheduleAll(this)
        TripAlarmScheduler.startIfActive(this)
        refreshStatus()
    }

    /** Android 12+ 精确闹钟权限：跳系统设置页授权 */
    private fun onExactAlarmClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:$packageName")))
            } catch (e: Throwable) {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
            }
        } else {
            Toast.makeText(this, "Android 12 以下无需单独授权精确闹钟", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onStartClicked() {
        val perms = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR)
            != PackageManager.PERMISSION_GRANTED
        ) perms.add(Manifest.permission.READ_CALENDAR)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) perms.add(Manifest.permission.POST_NOTIFICATIONS)

        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), REQ_PERMS)
            return
        }
        actuallyStart()
    }

    private fun actuallyStart() {
        // 注意这里必须是 Throwable：正则编译失败会抛 ExceptionInInitializerError，
        // 那是 Error 不是 Exception，1.7.2 就是在这里漏出去导致闪退的。
        try {
            TripAlarmScheduler.rescheduleAll(this)
            TripAlarmScheduler.startIfActive(this)
        } catch (t: Throwable) {
            Log.e("MainActivity", "启动失败", t)
            Toast.makeText(
                this,
                "启动时出错：${t.javaClass.simpleName}: ${t.message}",
                Toast.LENGTH_LONG,
            ).show()
            statusText.text = "启动失败：${t.javaClass.simpleName}: ${t.message}"
            tripText.text = t.stackTraceToString().take(1500)
            return
        }
        if (!TripAlarmScheduler.canScheduleExact(this)) {
            Toast.makeText(this, "请先授权精确闹钟，否则无法准时唤醒", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "已设置，发车前 2 小时自动显示实况", Toast.LENGTH_LONG).show()
        }
        refreshStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            actuallyStart()
        } else {
            Toast.makeText(this, "权限被拒绝，无法读取日历行程", Toast.LENGTH_LONG).show()
        }
    }

    private fun isA11yEnabled(): Boolean {
        val am = getSystemService(AccessibilityManager::class.java) ?: return false
        val cn = ComponentName(this, ScreenReaderService::class.java)
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC)
            .any { it.resolveInfo.serviceInfo.name == cn.className }
    }

    private fun isNotifListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        val cn = ComponentName(this, TripNotificationListener::class.java)
        return flat.split(":").any { it == cn.flattenToString() || it.contains(cn.className) }
    }

    private fun refreshStatus() {
        try {
            refreshStatusInner()
        } catch (e: Throwable) {
            // 读日历 / 解析行程出任何问题都不该让 App 起不来。
            // 直接把异常显示在界面上，用户截图即可定位。
            statusText.text = "状态读取失败：${e.javaClass.simpleName}: ${e.message}"
            tripText.text = e.stackTraceToString().take(1200)
        }
    }

    private fun refreshStatusInner() {
        val hasCalendar = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        val capsule = LiveCapsule(this)
        val flymeOk = capsule.isFlymeLiveAvailable()
        val a11yOk = isA11yEnabled()
        val notifOk = isNotifListenerEnabled()
        val alarmOk = TripAlarmScheduler.canScheduleExact(this)
        val nextAlarm = TripPrefs.getNextAlarmAt(this)

        statusText.text = buildString {
            append("精确闹钟　").append(if (alarmOk) "已授权" else "未授权").append("\n")
            append("日历权限　").append(if (hasCalendar) "已授权" else "未授权").append("\n")
            append("Flyme 实况　").append(if (flymeOk) "可用" else "降级为普通通知").append("\n")
            append("无障碍读屏　").append(if (a11yOk) "已开启" else "未开启").append("\n")
            append("通知监听　").append(if (notifOk) "已开启" else "未开启").append("\n")
            val onKinds = SceneSwitch.all(this@MainActivity).filter { it.value }.keys.map { it.label }
            append("提醒场景　").append(onKinds.joinToString(" / ").ifBlank { "全部关闭" }).append("\n")
            append("下次闹钟　").append(
                if (nextAlarm > 0) DateFormat.format("MM-dd HH:mm", nextAlarm) else "未设置",
            )
        }

        exactAlarmButton.text = if (alarmOk) "✓ 精确闹钟已授权" else "授权精确闹钟"
        a11yButton.text = if (a11yOk) "✓ 读屏已开启" else "开启识屏 · 无障碍读屏"
        notifListenerButton.text = if (notifOk) "✓ 通知监听已开启" else "开启动态 · 通知使用权"

        if (hasCalendar) {
            renderTrips()
        } else {
            tripText.text = "授权日历权限后，这里会显示识别到的行程。"
        }
    }

    /**
     * 行程列表。
     * 额外显示「日历原文」，方便确认座位号究竟有没有写进日历
     * （很多渠道只写了车次和时刻，座位号要从订单页识屏补全）。
     */
    private fun renderTrips() {
        val repo = CalendarRepository(this)
        val raws = repo.loadRawEvents()
        val rawById = raws.associateBy { it.id }
        val parsed = raws.mapNotNull { e ->
            TripParser.parse(
                eventId = e.id,
                title = e.title,
                description = e.description,
                location = e.location,
                begin = e.begin,
                end = e.end,
                extra = e.extra,
            )
        }
        val seen = parsed.map { it.trainNo to it.departAt }.toSet()
        val captured = TripPrefs.loadCapturedTrips(this)
            .filter { (it.trainNo to it.departAt) !in seen }
        val all = (parsed + captured).filter { SceneSwitch.isEnabled(it.kind, this) }

        if (all.isEmpty()) {
            tripText.text = "未识别到行程。\n用智行 / 12306 / 航旅纵横「添加到日历」，或打开订单页自动抓拍。"
            return
        }

        val sb = SpannableStringBuilder()
        sb.append("共 ${all.size} 个行程\n")
        all.sortedBy { it.departAt }.take(5).forEachIndexed { index, t ->
            if (index > 0) sb.append("\n")
            appendTrip(sb, t, rawById[t.eventId])
        }
        tripText.text = sb
    }

    private fun appendTrip(sb: SpannableStringBuilder, t: Trip, raw: CalendarRepository.RawEvent?) {
        val merged = TripStore.merge(t)
        val flight = t.kind == TripKind.FLIGHT
        val timeLabel = if (flight) "起飞" else "发车"

        sb.append(t.trainNo)
        if (t.fromStation.isNotBlank() && t.toStation.isNotBlank()) {
            sb.append("　").append(t.fromStation).append(" → ").append(t.toStation)
        }
        sb.append("\n")
        sb.append("$timeLabel ")
            .append(DateFormat.format("MM-dd HH:mm", t.departAt))
            .append("　").append(merged.status.label)

        sb.append("\n座位 ")
        if (merged.seat.isNotBlank()) {
            sb.append(merged.seat)
        } else {
            val start = sb.length
            sb.append("未识别")
            sb.setSpan(
                ForegroundColorSpan(Color.parseColor("#FFB0B4BA")),
                start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        if (merged.gate.isNotBlank()) {
            sb.append("　").append(if (flight) "登机口 " else "检票口 ").append(merged.gate)
        }

        // 原文：灰色小字，方便核对日历里到底写了什么
        val rawText = buildString {
            raw?.let {
                append(it.title)
                if (it.description.isNotBlank()) append("　").append(it.description)
                if (it.extra.isNotBlank()) append("　").append(it.extra)
            } ?: append(t.rawTitle)
        }.trim()
        if (rawText.isNotBlank()) {
            sb.append("\n")
            val start = sb.length
            sb.append("原文 ").append(rawText.take(90))
            sb.setSpan(
                ForegroundColorSpan(Color.parseColor("#FFA8ADB5")),
                start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            sb.setSpan(
                RelativeSizeSpan(0.9f),
                start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        sb.append("\n")
    }

    companion object {
        private const val REQ_PERMS = 1001
    }
}
