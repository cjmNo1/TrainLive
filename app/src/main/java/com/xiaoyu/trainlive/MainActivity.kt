package com.xiaoyu.trainlive

import android.Manifest
import android.app.AlertDialog
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.CompoundButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.xiaoyu.trainlive.capture.ScreenReaderService
import com.xiaoyu.trainlive.capture.TripNotificationListener
import com.xiaoyu.trainlive.data.CalendarRepository
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStatus
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.net.TrainSchedule
import com.xiaoyu.trainlive.notification.LiveCapsule
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.util.TripParser

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var tripText: TextView
    private lateinit var startButton: Button
    private lateinit var a11yButton: Button
    private lateinit var notifListenerButton: Button
    private lateinit var exactAlarmButton: Button
    private lateinit var arriveButton: Button
    private lateinit var sceneSwitches: Map<TripKind, Switch>

    // —— 首页「当前行程」大卡 ——
    private lateinit var heroCard: LinearLayout
    private lateinit var heroTile: ImageView
    private lateinit var heroNo: TextView
    private lateinit var heroKind: TextView
    private lateinit var heroStatus: TextView
    private lateinit var heroSeat: TextView
    private lateinit var heroRemain: TextView
    private lateinit var heroFrom: TextView
    private lateinit var heroDep: TextView
    private lateinit var heroTo: TextView
    private lateinit var heroArr: TextView
    private lateinit var heroTrack: ProgressBar
    private lateinit var heroEmpty: TextView
    /** 避免初始化时触发开关监听导致重复重排闹钟 */
    private var switchesInitializing = true
    /** 正在联网查时刻表，避免重入 */
    private var syncing = false

    /** 品牌主色（智行蓝），与实况卡片、主按钮同色；App 内不再跟随行程状态变化 */
    private val ACCENT = Color.parseColor("#FF2E7BF6")
    /** 色块的渐变终点：亮一档，和实况卡标题方块同一套画法 */
    private val ACCENT_LIGHT = Color.parseColor("#FF5A9BFB")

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
        arriveButton = findViewById(R.id.btn_arrive)

        sceneSwitches = mapOf(
            TripKind.TRAIN to findViewById(R.id.switch_train),
            TripKind.FLIGHT to findViewById(R.id.switch_flight),
        )
        heroCard = findViewById(R.id.hero_card)
        heroTile = findViewById(R.id.hero_tile)
        heroNo = findViewById(R.id.hero_no)
        heroKind = findViewById(R.id.hero_kind)
        heroStatus = findViewById(R.id.hero_status)
        heroSeat = findViewById(R.id.hero_seat)
        heroRemain = findViewById(R.id.hero_remain)
        heroFrom = findViewById(R.id.hero_from)
        heroDep = findViewById(R.id.hero_dep)
        heroTo = findViewById(R.id.hero_to)
        heroArr = findViewById(R.id.hero_arr)
        heroTrack = findViewById(R.id.hero_track)
        heroEmpty = findViewById(R.id.hero_empty)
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
        arriveButton.setOnClickListener { editArriveTime() }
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
        syncArrivals()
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
        // 先刷新状态，才能拿到「下次闹钟」的真实值再决定说什么。
        // 之前无论有没有排上闹钟都弹「已设置」，而同一屏的「下次闹钟」写着
        // 「未设置」—— 票已过期时就是这样，用户看到的是一句假话。
        refreshStatus()
        if (!TripAlarmScheduler.canScheduleExact(this)) {
            Toast.makeText(this, "请先授权精确闹钟，否则无法准时唤醒", Toast.LENGTH_LONG).show()
        } else if (TripPrefs.getNextAlarmAt(this) > 0) {
            Toast.makeText(this, "已设置，发车前 2 小时自动显示实况", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "暂时没有待提醒的行程，有票后会自动排上", Toast.LENGTH_LONG).show()
        }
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

    /**
     * 首页大卡：把「正在进行 / 最近的一趟」摊开。
     *
     * 数据全部走 TripStore.merge，与锁屏实况是同一个状态机 —— 这里只负责
     * 排版，不再自己推断状态，否则迟早出现「App 说检票中、锁屏说候车」。
     * 轨道进度也刻意用与实况相同的线性时间推算，不做第二套算法。
     */
    private fun updateHero() {
        val trips = runCatching { loadTrips().first }.getOrDefault(emptyList())
        val now = System.currentTimeMillis()

        // 优先「正在窗口里」的那一趟；否则最近的一趟未出发；都没有就取最后一趟
        fun windowEnd(t: Trip) = if (t.arriveAt > t.departAt) t.arriveAt else t.departAt + 6 * 3600_000L
        val trip = trips.firstOrNull { now in (it.departAt - 3 * 3600_000L)..(windowEnd(it) + 30 * 60_000L) }
            ?: trips.filter { it.departAt > now }.minByOrNull { it.departAt }
            ?: trips.maxByOrNull { it.departAt }

        if (trip == null) {
            heroEmpty.visibility = View.VISIBLE
            heroStatus.text = "空闲"
            heroStatus.background = pill(null)
            heroStatus.setTextColor(Color.parseColor("#FF6B7280"))
            heroNo.text = "—"
            heroKind.text = ""
            heroSeat.text = "—"
            heroRemain.text = ""
            heroFrom.text = "—"; heroTo.text = "—"
            heroDep.text = "--:--"; heroArr.text = "--:--"
            heroTile.setImageDrawable(null)
            heroTile.background = null
            heroTrack.progress = 0
            return
        }
        heroEmpty.visibility = View.GONE

        val merged = TripStore.merge(trip)
        val flight = trip.kind == TripKind.FLIGHT
        // App 里不跟状态换色（v1.12.1）。
        //
        // 通知卡片早就把这个毛病改掉了，首页大卡却还在按状态跳色：同一趟车
        // 刷新两次，色块从橙变蓝再变绿，看着像换了个应用；而且每次抬眼都得
        // 重新认一遍「这个色 = 现在什么阶段」。这里和卡片保持同一套分工 ——
        // 颜色只做品牌，状态交给胶囊里那两个字说。
        val color = ACCENT
        val d = resources.displayMetrics.density
        val arrEff = if (trip.arriveAt > trip.departAt) trip.arriveAt else 0L

        heroNo.text = trip.trainNo.ifBlank { "行程" }
        heroKind.text = (if (flight) "航班" else "火车") +
            " · " + DateFormat.format("MM-dd", trip.departAt)

        heroTile.setImageResource(if (flight) R.drawable.ic_flight_card else R.drawable.ic_train_card)
        heroTile.imageTintList = ColorStateList.valueOf(Color.WHITE)
        heroTile.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(ACCENT_LIGHT, ACCENT),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 11 * d
        }

        // 与实况卡同一套措辞：状态机里叫「已发车」，卡片和胶囊上写「运行中」，
        // 首页也跟着写「运行中」，免得同一趟车在两个地方叫两个名字
        heroStatus.text = when (merged.status) {
            TripStatus.DEPARTED -> "运行中"
            TripStatus.TAKEOFF -> "飞行中"
            TripStatus.ARRIVED -> if (flight) "已落地" else "已到站"
            else -> merged.status.label
        }
        heroStatus.background = pill(color)
        // 底色固定是主色，白字永远压得住（4.0:1），不必再按亮度算
        heroStatus.setTextColor(Color.WHITE)

        heroSeat.text = buildList {
            if (trip.seat.isNotBlank()) add(trip.seat)
            if (merged.gate.isNotBlank()) {
                add("${if (flight) "登机口" else "检票口"} ${merged.gate}")
            }
        }.joinToString(" · ").ifBlank { "座位待确认" }

        heroFrom.text = trip.fromStation.ifBlank { "—" }
        heroTo.text = trip.toStation.ifBlank { "—" }
        heroDep.text = DateFormat.format("HH:mm", trip.departAt)
        heroArr.text = if (arrEff > 0) DateFormat.format("HH:mm", arrEff) else "--:--"

        // 进度与剩余时间：与实况卡一致（到点即 100，未出发为 0）
        val progress = when {
            arrEff > trip.departAt && now >= arrEff -> 100
            arrEff > trip.departAt && now > trip.departAt ->
                (((now - trip.departAt).toFloat() / (arrEff - trip.departAt)) * 100).toInt().coerceIn(2, 99)
            now > trip.departAt -> 50
            else -> 0
        }
        heroTrack.progress = progress
        heroTrack.progressTintList = ColorStateList.valueOf(color)

        heroRemain.text = when {
            merged.status.isFinished -> "已结束"
            now < trip.departAt -> humanLeft(trip.departAt - now) + "后发车"
            arrEff > now -> humanLeft(arrEff - now) + "后到达"
            else -> ""
        }
    }

    /** 圆角胶囊背景（Activity 里可以直接给 View 设 drawable，不像 RemoteViews 受限） */
    private fun pill(color: Int?): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 20 * resources.displayMetrics.density
        setColor(color ?: Color.parseColor("#14000000"))
    }

    /** 剩余时长：超过 1 小时给「X 小时 Y 分」，否则「X 分钟」 */
    private fun humanLeft(ms: Long): String {
        val mins = (ms / 60_000L).coerceAtLeast(1).toInt()
        return when {
            mins < 60 -> "$mins 分钟"
            mins % 60 == 0 -> "${mins / 60} 小时"
            else -> "${mins / 60} 小时 ${mins % 60} 分"
        }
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

        // 一行一个「●」，绿点=已就绪、橙点=还需要处理。
        // 纯文字清单看不出哪几项是「红的」，加了颜色才能一眼扫完。
        val onKinds = SceneSwitch.all(this@MainActivity).filter { it.value }.keys.map { it.label }
        statusText.text = SpannableStringBuilder().apply {
            statusLine(this, alarmOk, "精确闹钟", if (alarmOk) "已授权" else "未授权")
            statusLine(this, hasCalendar, "日历权限", if (hasCalendar) "已授权" else "未授权")
            statusLine(this, flymeOk, "Flyme 实况", if (flymeOk) "可用" else "降级为普通通知")
            statusLine(this, a11yOk, "无障碍读屏", if (a11yOk) "已开启" else "未开启")
            statusLine(this, notifOk, "通知监听", if (notifOk) "已开启" else "未开启")
            statusLine(this, onKinds.isNotEmpty(), "提醒场景", onKinds.joinToString(" / ").ifBlank { "全部关闭" })
            statusLine(
                this, nextAlarm > 0, "下次闹钟",
                if (nextAlarm > 0) DateFormat.format("MM-dd HH:mm", nextAlarm).toString() else "未设置",
            )
        }

        // 行首已经有彩色图标，这里只改文案状态，不再叠一个 ✓（会挤成两行）
        exactAlarmButton.text = if (alarmOk) "精确闹钟　已授权" else "授权精确闹钟"
        a11yButton.text = if (a11yOk) "识屏读屏　已开启" else "开启识屏 · 无障碍读屏"
        notifListenerButton.text =
            if (notifOk) "通知使用权　已开启" else "开启动态 · 通知使用权"

        updateHero()
        if (hasCalendar) {
            renderTrips()
        } else {
            tripText.text = "授权日历权限后，这里会显示识别到的行程。"
        }
    }

    /** 状态清单的一行：彩色圆点 + 名称 + 值 */
    private fun statusLine(sb: SpannableStringBuilder, ok: Boolean, label: String, value: String) {
        val start = sb.length
        sb.append("● ")
        sb.setSpan(
            ForegroundColorSpan(Color.parseColor(if (ok) "#FF22C55E" else "#FFFFB020")),
            start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        sb.append(label).append("　").append(value)
        if (label != "下次闹钟") sb.append("\n")
    }

    /**
     * 行程列表。
     * 额外显示「日历原文」，方便确认座位号究竟有没有写进日历
     * （很多渠道只写了车次和时刻，座位号要从订单页识屏补全）。
     */
    private fun renderTrips() {
        val (all, rawById) = loadTrips()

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

    /**
     * 联网补全到达时刻。
     *
     * 日历里的「1 小时占位」不含真实到达，这里用 12306 官方时刻表补上（只查火车）。
     * 放在后台线程，拿到结果后重排闹钟并刷新界面。
     */
    private fun syncArrivals() {
        if (syncing) return
        syncing = true
        Thread {
            var changed = false
            try {
                val (all, _) = loadTrips()
                // 不只看「有没有到达时间」：日历里的值可能是 12306 动态改写的
                // 「预计到达」（如 17:10），只要没核对过官方时刻表就核对一次。
                // 手动补过的以用户为准，不再查。
                all.filter {
                    it.kind == TripKind.TRAIN &&
                        TripPrefs.getArriveOverride(it, this) < 0 &&
                        TripPrefs.getArriveAuto(it, this) <= 0L
                }
                    .take(3)
                    .forEach { t ->
                        val at = TrainSchedule.lookupArrival(
                            applicationContext, t.trainNo, t.toStation, t.departAt,
                        )
                        if (at > 0L) {
                            TripPrefs.setArriveAuto(t, at, applicationContext)
                            changed = true
                        }
                    }
            } catch (t: Throwable) {
                Log.w("MainActivity", "联网补到达时间失败: ${t.javaClass.simpleName}", t)
            } finally {
                syncing = false
            }
            if (changed) runOnUiThread {
                TripAlarmScheduler.rescheduleAll(this)
                TripAlarmScheduler.startIfActive(this)
                refreshStatus()
            }
        }.start()
    }

    /** 读日历 + 抓拍，去重并贴上手动补的到达时间 */
    private fun loadTrips(): Pair<List<Trip>, Map<Long, CalendarRepository.RawEvent>> {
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
        val all = (parsed + captured)
            .filter { SceneSwitch.isEnabled(it.kind, this) }
            .map { TripStore.withOverride(it) }
        return all to rawById
    }

    private fun appendTrip(sb: SpannableStringBuilder, t: Trip, raw: CalendarRepository.RawEvent?) {
        val merged = TripStore.merge(t)
        val flight = t.kind == TripKind.FLIGHT
        val timeLabel = if (flight) "起飞" else "发车"
        val arriveLabel = "到达"

        // 行首圆点同样只做品牌色（v1.12.1），状态改由浓淡表达：
        // 进行中的实心、已结束的淡到 25%。一屏好几趟车时照样分得出，
        // 但不会出现「六种颜色在列表里跳」的局面。
        val dotStart = sb.length
        sb.append("● ")
        val dotColor = if (merged.status.isFinished) {
            ColorUtils.setAlphaComponent(ACCENT, 60)
        } else {
            ACCENT
        }
        sb.setSpan(
            ForegroundColorSpan(dotColor), dotStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        sb.append(t.trainNo)
        if (t.fromStation.isNotBlank() && t.toStation.isNotBlank()) {
            sb.append("　").append(t.fromStation).append(" → ").append(t.toStation)
        }
        sb.append("\n")
        sb.append("$timeLabel ")
            .append(DateFormat.format("MM-dd HH:mm", t.departAt))
            .append("　").append(merged.status.label)

        // 到达时间：三个来源分开标出来，方便判断是「日历没写」还是「解析错了」
        sb.append("\n$arriveLabel ")
        when {
            TripPrefs.getArriveOverride(t, this) >= 0 ->
                sb.append(DateFormat.format("MM-dd HH:mm", t.arriveAt)).append("（手动补）")
            t.arriveAt > 0 ->
                sb.append(DateFormat.format("MM-dd HH:mm", t.arriveAt)).append("（来自日历文本）")
            else -> {
                val start = sb.length
                sb.append("未识别（日历里没有到达时间）")
                sb.setSpan(
                    ForegroundColorSpan(Color.parseColor("#FFF08C3E")),
                    start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }

        // 诊断：日历事件的原始区间。1 小时 = 12306 写的占位值，与真实车程无关
        sb.append("\n")
        val diagStart = sb.length
        if (raw != null && raw.end > raw.begin) {
            val mins = (raw.end - raw.begin) / 60_000L
            val placeholder = mins in 55..65
            sb.append("日历区间 ")
                .append(DateFormat.format("HH:mm", raw.begin)).append("–")
                .append(DateFormat.format("HH:mm", raw.end))
                .append("（${mins} 分钟")
                .append(if (placeholder) "，1 小时占位，不作为到达时间" else "")
                .append("）")
        } else {
            sb.append("日历区间 未提供结束时间")
        }
        sb.setSpan(
            ForegroundColorSpan(Color.parseColor("#FFA8ADB5")),
            diagStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        sb.setSpan(
            RelativeSizeSpan(0.9f),
            diagStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )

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

    /**
     * 补到达时间：日历里只有「13:02–14:02」这种 1 小时占位时，真实到达（17:03）
     * 先由 App 去 12306 时刻表核一次；核不到（接口失败、非火车、境外车次）
     * 才需要手动补一次，之后一直沿用。
     */
    private fun editArriveTime() {
        val (all, _) = loadTrips()
        if (all.isEmpty()) {
            Toast.makeText(this, "还没有识别到行程", Toast.LENGTH_SHORT).show()
            return
        }
        val sorted = all.sortedBy { it.departAt }
        val labels = sorted.map { t ->
            val dep = DateFormat.format("MM-dd HH:mm", t.departAt)
            val arr = if (t.arriveAt > 0) DateFormat.format("HH:mm", t.arriveAt).toString() else "未识别"
            "${t.trainNo}　$dep 发车　到达 $arr"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("为哪趟行程补到达时间？")
            .setItems(labels) { _, which -> askArriveTime(sorted[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun askArriveTime(trip: Trip) {
        val input = android.widget.EditText(this).apply {
            hint = "如 17:03"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_DATETIME
            val current = TripPrefs.getArriveOverride(trip, this@MainActivity)
            if (current >= 0) {
                setText(String.format("%02d:%02d", current / 60, current % 60))
            }
        }
        val holder = android.widget.FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("${trip.trainNo} 到达时间")
            .setMessage("留空则清除。补过后卡片右侧就会显示真实到达时间，「即将到站」也按它算。")
            .setView(holder)
            .setPositiveButton("保存") { _, _ ->
                val minutes = parseClock(input.text.toString())
                if (minutes < 0) {
                    Toast.makeText(this, "时间格式不对，填 17:03 这样", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                TripPrefs.setArriveOverride(trip, minutes, this)
                TripAlarmScheduler.rescheduleAll(this)
                TripAlarmScheduler.startIfActive(this)
                refreshStatus()
                Toast.makeText(
                    this,
                    "${trip.trainNo} 到达时间已设为 ${String.format("%02d:%02d", minutes / 60, minutes % 60)}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNeutralButton("清除") { _, _ ->
                TripPrefs.setArriveOverride(trip, -1, this)
                TripAlarmScheduler.rescheduleAll(this)
                refreshStatus()
            }
            .show()
    }

    /** 「17:03」「17：03」「1703」都认；无法解析返回 -1 */
    private fun parseClock(raw: String): Int {
        val s = raw.trim().replace("：", ":").replace(" ", "")
        if (s.isEmpty()) return -1
        val parts = s.split(":")
        val h: Int
        val m: Int
        if (parts.size == 2) {
            h = parts[0].toIntOrNull() ?: return -1
            m = parts[1].toIntOrNull() ?: return -1
        } else if (s.length == 4 && s.all { it.isDigit() }) {
            h = s.substring(0, 2).toInt()
            m = s.substring(2, 4).toInt()
        } else {
            return -1
        }
        if (h !in 0..23 || m !in 0..59) return -1
        return h * 60 + m
    }

    companion object {
        private const val REQ_PERMS = 1001
    }
}
