package com.uinnova.trainlive

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import com.uinnova.trainlive.data.TripKind
import com.uinnova.trainlive.data.TripPrefs
import com.uinnova.trainlive.data.TripStore
import com.uinnova.trainlive.notification.LiveCapsule
import com.uinnova.trainlive.scheduler.TripAlarmScheduler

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
            TripKind.MEETING to findViewById(R.id.switch_meeting),
            TripKind.EXPRESS to findViewById(R.id.switch_express),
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
        if (TripAlarmScheduler.canScheduleExact(this)) {
            TripAlarmScheduler.rescheduleAll(this)
            TripAlarmScheduler.startIfActive(this)
        }
        refreshStatus()
    }

    /** Android 12+ 精确闹钟权限：跳系统设置页授权 */
    private fun onExactAlarmClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:$packageName")))
            } catch (e: Exception) {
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
        TripAlarmScheduler.rescheduleAll(this)
        TripAlarmScheduler.startIfActive(this)
        if (!TripAlarmScheduler.canScheduleExact(this)) {
            Toast.makeText(this, "⚠️ 请先授权精确闹钟，否则无法准时唤醒", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "闹钟已设置，发车前 2 小时自动显示实况胶囊", Toast.LENGTH_LONG).show()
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
        val hasCalendar = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        val capsule = LiveCapsule(this)
        val flymeOk = capsule.isFlymeLiveAvailable()
        val a11yOk = isA11yEnabled()
        val notifOk = isNotifListenerEnabled()
        val alarmOk = TripAlarmScheduler.canScheduleExact(this)
        val nextAlarm = TripPrefs.getNextAlarmAt(this)

        statusText.text = buildString {
            append("① 精确闹钟: ").append(if (alarmOk) "✅ 已授权" else "❌ 未授权（点下方按钮）").append("\n")
            append("② 日历权限: ").append(if (hasCalendar) "✅" else "❌ 未授权").append("\n")
            append("③ Flyme 实况: ").append(if (flymeOk) "✅ 可用" else "⚠️ 降级为普通通知").append("\n")
            append("④ 无障碍读屏: ").append(if (a11yOk) "✅ 已开启" else "⚠️ 未开启").append("\n")
            append("⑤ 通知监听: ").append(if (notifOk) "✅ 已开启" else "⚠️ 未开启").append("\n")
            val onKinds = SceneSwitch.all(this@MainActivity).filter { it.value }.keys.map { it.label }
            append("已开启场景: ").append(onKinds.joinToString("/").ifBlank { "无（全关）" }).append("\n")
            if (nextAlarm > 0) {
                append("下次闹钟: ")
                    .append(android.text.format.DateFormat.format("MM-dd HH:mm", nextAlarm))
            } else {
                append("下次闹钟: 未设置（点「启用行程提醒」）")
            }
        }
        exactAlarmButton.text = if (alarmOk) "✓ 精确闹钟已授权" else "授权精确闹钟（Android 12+ 必须）"
        a11yButton.text = if (a11yOk) "✓ 读屏已开启（点此进入设置）" else "开启识屏 · 无障碍读屏授权"
        notifListenerButton.text = if (notifOk) "✓ 通知监听已开启" else "开启动态 · 通知使用权授权"

        if (hasCalendar) {
            val trips = CalendarRepository(this).loadUpcomingTrips().toMutableList()
            val seen = trips.map { it.trainNo to it.departAt }.toSet()
            trips.addAll(TripPrefs.loadCapturedTrips(this).filter { (it.trainNo to it.departAt) !in seen })
            // 只展示已开启场景的行程
            val enabledTrips = trips.filter { SceneSwitch.isEnabled(it.kind, this) }
            tripText.text = if (enabledTrips.isEmpty()) {
                "未识别到已开启场景的行程。\n火车/机票：智行/航旅纵横「添加到日历」或打开订单页自动抓拍\n会议：打开微信/企微会议消息\n快递：等派送通知即可"
            } else {
                buildString {
                    append("识别到 ${enabledTrips.size} 个行程：\n\n")
                    enabledTrips.sortedBy { it.departAt }.take(5).forEach { t ->
                        val merged = TripStore.merge(t)
                        val timeLabel = when (t.kind) {
                            com.uinnova.trainlive.data.TripKind.MEETING -> "开会"
                            com.uinnova.trainlive.data.TripKind.EXPRESS -> "派送"
                            else -> "发车"
                        }
                        append("• [${t.kind.label}] ${t.trainNo}")
                        if (t.fromStation.isNotBlank()) append(" ${t.fromStation}${if (t.toStation.isNotBlank()) "→${t.toStation}" else ""}")
                        append("\n  状态 ${merged.status.label}")
                        append("\n  $timeLabel ${android.text.format.DateFormat.format("MM-dd HH:mm", t.departAt)}")
                        if (merged.gate.isNotBlank()) {
                            val gateLabel = when (t.kind) {
                                com.uinnova.trainlive.data.TripKind.MEETING -> "平台"
                                com.uinnova.trainlive.data.TripKind.EXPRESS -> "取件码"
                                else -> "检票口"
                            }
                            append("\n  $gateLabel ${merged.gate}")
                        }
                        if (t.seat.isNotBlank()) append("\n  ${t.seat}")
                        if (merged.fromSource != "calendar") append("\n  ↳ 动态来源: ${merged.fromSource}")
                        append("\n")
                    }
                }
            }
        } else {
            tripText.text = "授权日历权限后，这里会显示识别到的行程。"
        }
    }

    companion object {
        private const val REQ_PERMS = 1001
    }
}
