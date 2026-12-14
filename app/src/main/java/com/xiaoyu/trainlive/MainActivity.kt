package com.xiaoyu.trainlive

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.app.TimePickerDialog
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
import java.util.Calendar
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.xiaoyu.trainlive.capture.ScreenReaderService
import com.xiaoyu.trainlive.capture.TripNotificationListener
import com.xiaoyu.trainlive.data.CalendarRepository
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripEdit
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
    private lateinit var tripCount: TextView
    private lateinit var tripList: LinearLayout
    private lateinit var startButton: Button
    private lateinit var a11yButton: Button
    private lateinit var notifListenerButton: Button
    private lateinit var exactAlarmButton: Button
    private lateinit var sceneSwitches: Map<TripKind, Switch>

    // —— 首页「当前行程」大卡 ——
    private lateinit var heroCard: LinearLayout
    private lateinit var heroIcon: ImageView
    private lateinit var heroNo: TextView
    private lateinit var heroKind: TextView
    private lateinit var heroStatus: TextView
    private lateinit var heroSeat: TextView
    private lateinit var heroSeatLabel: TextView
    private lateinit var heroRemain: TextView
    private lateinit var heroRemainLabel: TextView
    private lateinit var heroGate: TextView
    private lateinit var heroGateLabel: TextView
    private lateinit var heroFrom: TextView
    private lateinit var heroDep: TextView
    private lateinit var heroTo: TextView
    private lateinit var heroArr: TextView
    private lateinit var heroTrack: ProgressBar
    private lateinit var heroEmpty: TextView
    /** updateHero 当前展示的行程，供点按编辑时取 eventId/原值；无行程为 null */
    private var heroCurrentTrip: Trip? = null
    /** 避免初始化时触发开关监听导致重复重排闹钟 */
    private var switchesInitializing = true
    /** 正在联网查时刻表，避免重入 */
    private var syncing = false
    /** 行程列表里「历史出行」是否展开；默认收起，只看得到总条数 */
    private var historyExpanded = false

    /** 品牌主色（智行蓝），与实况卡片、主按钮同色；App 内不再跟随行程状态变化 */
    private val ACCENT = Color.parseColor("#FF2E7BF6")

    /** 航班的票根色：跟票头同一个红，列表里也能一眼分出飞机和火车 */
    private val FLIGHT_RED = Color.parseColor("#FFB33A33")
    /** 色块的渐变终点：亮一档，和实况卡标题方块同一套画法 */
    private val ACCENT_LIGHT = Color.parseColor("#FF5A9BFB")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        TripStore.init(applicationContext)

        statusText = findViewById(R.id.status_text)
        tripText = findViewById(R.id.trip_text)
        tripCount = findViewById(R.id.trip_count)
        tripList = findViewById(R.id.trip_list)
        startButton = findViewById(R.id.start_button)
        a11yButton = findViewById(R.id.btn_a11y)
        notifListenerButton = findViewById(R.id.btn_notif_listener)
        exactAlarmButton = findViewById(R.id.btn_exact_alarm)

        sceneSwitches = mapOf(
            TripKind.TRAIN to findViewById(R.id.switch_train),
            TripKind.FLIGHT to findViewById(R.id.switch_flight),
            TripKind.SHOW to findViewById(R.id.switch_show),
        )
        heroCard = findViewById(R.id.hero_card)
        heroIcon = findViewById(R.id.hero_icon)
        heroNo = findViewById(R.id.hero_no)
        heroKind = findViewById(R.id.hero_kind)
        heroStatus = findViewById(R.id.hero_status)
        heroSeat = findViewById(R.id.hero_seat)
        heroSeatLabel = findViewById(R.id.hero_seat_label)
        heroRemain = findViewById(R.id.hero_remain)
        heroRemainLabel = findViewById(R.id.hero_remain_label)
        heroGate = findViewById(R.id.hero_gate)
        heroGateLabel = findViewById(R.id.hero_gate_label)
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
        // 演示入口：没有真实行程的人也能先看到状态栏、通知卡、小组件长什么样
        findViewById<TextView>(R.id.demo_button).setOnClickListener {
            startActivity(Intent(this, DemoActivity::class.java))
        }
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
            showTripHint(t.stackTraceToString().take(1500))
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

        // 优先「正在窗口里」的那一趟；否则最近的一趟还没结束的；全都结束了就回到空闲。
        // 不能再退回「最后一趟」—— 历史攒多了以后，大卡会一直挂着上个月的一趟车，
        // 用户会以为 App 还在管这趟。
        fun windowEnd(t: Trip) = if (t.arriveAt > t.departAt) t.arriveAt else t.departAt + 6 * 3600_000L
        val trip = trips.firstOrNull {
            now in (it.departAt - 3 * 3600_000L)..(windowEnd(it) + 30 * 60_000L) && !it.isOver(now)
        }
            ?: trips.filter { !it.isOver(now) }.minByOrNull { it.departAt }

        if (trip == null) {
            heroCurrentTrip = null
            bindHeroEditingLive()
            heroEmpty.visibility = View.VISIBLE
            heroStatus.text = "空闲"
            heroNo.text = "—"
            heroKind.text = ""
            heroSeat.text = "—"
            heroGate.text = "—"
            heroRemain.text = "—"
            heroFrom.text = "—"; heroTo.text = "—"
            heroDep.text = "--:--"; heroArr.text = "--:--"
            heroIcon.setImageDrawable(null)
            heroTrack.progress = 0
            return
        }
        heroEmpty.visibility = View.GONE
        heroCurrentTrip = trip

        val merged = TripStore.merge(trip)
        val flight = trip.kind == TripKind.FLIGHT
        val show = trip.kind == TripKind.SHOW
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
        // 演出：把场馆挪到类型行，让左右两侧的大字留给「开始 / 散场」这对对称标签
        heroKind.text = if (show) {
            buildString {
                append("演出")
                if (trip.fromStation.isNotBlank()) append(" · ").append(trip.fromStation)
                append(" · ").append(DateFormat.format("MM-dd", trip.departAt))
            }
        } else {
            (if (flight) "航班" else "火车") + " · " + DateFormat.format("MM-dd", trip.departAt)
        }

        heroCard.setBackgroundResource(
            if (flight) R.drawable.bg_hero_flight else R.drawable.bg_hero,
        )
        heroIcon.setImageResource(
            if (show) R.drawable.ic_movie_card
            else if (flight) R.drawable.ic_flight_card
            else R.drawable.ic_train_card,
        )
        heroIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#CCFFFFFF"))

        // 与实况卡同一套措辞：状态机里叫「已发车」，卡片和胶囊上写「运行中」，
        // 首页也跟着写「运行中」，免得同一趟车在两个地方叫两个名字
        heroStatus.text = if (show) {
            showStatus(trip, now)
        } else when (merged.status) {
            TripStatus.DEPARTED -> "运行中"
            TripStatus.TAKEOFF -> "飞行中"
            TripStatus.ARRIVED -> if (flight) "已落地" else "已到站"
            else -> merged.status.label
        }
        // 票头是蓝底，状态标签固定成白色玻璃片：底色不动，只换那两个字
        heroStatus.setTextColor(Color.WHITE)

        heroSeatLabel.text = if (show || flight) "座位" else "车厢 · 座位"
        heroSeat.text = prettySeat(trip.seat)
        heroGateLabel.text = if (show) "影厅" else if (flight) "登机口" else "检票口"
        heroGate.text = merged.gate.ifBlank { "—" }

        // 演出：左右两侧的大字用「开始 / 散场」这对对称标签，场馆已挪到类型行，
        // 时刻仍放在各自下方的小字里。这样一眼就看得出「几点开场、几点散场」。
        heroFrom.text = if (show) "开始" else trip.fromStation.ifBlank { "—" }
        heroTo.text = if (show) "散场" else trip.toStation.ifBlank { "—" }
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

        // 第三格：还在路上给「还剩多久」，没发车给「距发车」，结束给「已结束」。
        // 时间到了却没等到到站确认（晚点是常态，时刻表不判到站）时不能留一个「—」，
        // 那看着像渲染失败 —— 直接说「已过点」，把判断交回给人。
        val overSchedule = arrEff in 1..now
        heroRemainLabel.text = when {
            show -> if (now < trip.departAt) "距开场" else "距散场"
            now < trip.departAt -> "距发车"
            overSchedule && !merged.status.isFinished -> "到达"
            else -> "剩余"
        }
        heroRemain.text = when {
            show -> when {
                arrEff in 1..now -> "已散场"
                now < trip.departAt -> humanLeft(trip.departAt - now)
                arrEff > now -> humanLeft(arrEff - now)
                else -> "—"
            }
            merged.status.isFinished -> "已结束"
            now < trip.departAt -> humanLeft(trip.departAt - now)
            overSchedule -> "已过点"
            arrEff > now -> humanLeft(arrEff - now)
            else -> "—"
        }
        // 字段的「可编辑」下划线与点按/长按分发随当前行程刷新
        bindHeroEditingLive()
    }

    // ==================== 大卡字段手动校正 ====================
    // 演出：开始 / 结束 / 座位 / 影厅都能点按改；航班：只开放到达（落地）时间。
    // 火车不开放——到达已有 12306 自动核对，避免和那套逻辑打架。

    /** 当前大卡是否允许编辑某个字段；顺便决定是否显示「可点按改」的虚线提示 */
    private fun editable(t: Trip?, field: String): Boolean {
        val trip = t ?: return false
        return when (field) {
            "name" -> trip.kind == TripKind.SHOW
            // 「开始 / 散场」两个大字只在演出场景存在；航班的大字是机场名，不挂点击
            "depart", "startBig", "endBig" -> trip.kind == TripKind.SHOW
            "arrive" -> trip.kind == TripKind.SHOW || trip.kind == TripKind.FLIGHT
            "seat", "gate" -> trip.kind == TripKind.SHOW
            else -> false
        }
    }

    /** 给可编辑字段加下划线提示；点按编辑、长按清除恢复自动。每次刷新重新绑定，闭包捕获最新行程 */
    private fun markEditable(tv: TextView, field: String) {
        val ok = editable(heroCurrentTrip, field)
        tv.paintFlags = if (ok) tv.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                        else tv.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
        tv.setOnClickListener { if (ok) editField(field) }
        tv.setOnLongClickListener { if (ok) clearField(field) else false }
    }

    /** 大卡字段统一挂编辑能力（在 updateHero 末尾调用，随当前行程实时变化） */
    private fun bindHeroEditingLive() {
        markEditable(heroNo, "name")
        markEditable(heroDep, "depart")
        markEditable(heroArr, "arrive")
        markEditable(heroSeat, "seat")
        markEditable(heroGate, "gate")
        // 演出时「开始 / 散场」两个大字本身也可点改（火车/航班时它们是站名，editable 会拒掉）
        heroFrom.setOnClickListener { if (editable(heroCurrentTrip, "startBig")) editField("depart") }
        heroTo.setOnClickListener { if (editable(heroCurrentTrip, "endBig")) editField("arrive") }
    }

    /** 编辑后的落库 + 联动：重排闹钟、重排服务、刷新界面 */
    private fun applyEdit(mutate: (TripEdit) -> TripEdit) {
        val trip = heroCurrentTrip ?: return
        val cur = TripPrefs.getEdit(trip.eventId, this) ?: TripEdit(trip.eventId)
        TripPrefs.setEdit(mutate(cur), this)
        TripAlarmScheduler.rescheduleAll(this)
        TripAlarmScheduler.startIfActive(this)
        refreshStatus()
    }

    private fun editField(field: String) {
        val trip = heroCurrentTrip ?: return
        if (!editable(trip, field)) return
        when (field) {
            "name" -> editText(field, "演出名称", trip.trainNo)
            "depart", "arrive" -> editTime(trip, field)
            "seat" -> editText(field, "座位", trip.seat)
            "gate" -> editText(field, "影厅", trip.gate)
        }
    }

    private fun clearField(field: String): Boolean {
        val trip = heroCurrentTrip ?: return false
        if (!editable(trip, field)) return false
        when (field) {
            "name" -> applyEdit { it.copy(name = "") }
            "depart" -> applyEdit { it.copy(departAt = 0L) }
            "arrive" -> applyEdit { it.copy(arriveAt = 0L) }
            "seat" -> applyEdit { it.copy(seat = "") }
            "gate" -> applyEdit { it.copy(gate = "") }
        }
        Toast.makeText(this, "已恢复自动识别", Toast.LENGTH_SHORT).show()
        return true
    }

    /** 滚轮时间选择；点「清除」等于恢复自动识别 */
    private fun editTime(trip: Trip, field: String) {
        val isStart = field == "depart"
        val currentMs = if (isStart) trip.departAt else trip.arriveAt
        val baseMs = if (currentMs > 0) currentMs else System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = baseMs }
        val picker = TimePickerDialog(
            this,
            { _, hour, minute ->
                val ts = clockToMillis(trip, hour, minute, isStart)
                if (ts > 0) {
                    applyEdit { if (isStart) it.copy(departAt = ts) else it.copy(arriveAt = ts) }
                    Toast.makeText(this, "已手动校正${if (isStart) "开始" else "结束"}时间", Toast.LENGTH_SHORT).show()
                }
            },
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            true,
        )
        picker.setTitle("${if (isStart) "开始" else "结束"}时间 · 点按滚轮选择")
        picker.setButton(AlertDialog.BUTTON_NEUTRAL, "恢复自动") { _, _ ->
            applyEdit { if (isStart) it.copy(departAt = 0L) else it.copy(arriveAt = 0L) }
            Toast.makeText(this, "已恢复自动识别", Toast.LENGTH_SHORT).show()
        }
        picker.show()
    }

    /** 把时:分落在合理的那一天：开始沿用原日期；结束早于开始则视为次日 */
    private fun clockToMillis(trip: Trip, hour: Int, minute: Int, isStart: Boolean): Long {
        val anchor = if (trip.departAt > 0) trip.departAt else System.currentTimeMillis()
        val c = Calendar.getInstance().apply { timeInMillis = anchor }
        c.set(Calendar.HOUR_OF_DAY, hour)
        c.set(Calendar.MINUTE, minute)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        var t = c.timeInMillis
        if (!isStart && t <= trip.departAt) t += 24 * 60 * 60_000L
        return t
    }

    /** 文本字段（演出名称 / 座位 / 影厅）：留空并保存 = 恢复自动 */
    private fun editText(field: String, label: String, current: String) {
        val input = android.widget.EditText(this).apply {
            setText(current)
            setSingleLine()
            hint = "输入$label，留空则恢复自动识别"
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        AlertDialog.Builder(this)
            .setTitle("修改$label")
            .setMessage(
                if (field == "name") "标题取自日历事件名，识别不全或太啰嗦时可以改成你想要的说法；留空保存则恢复自动。"
                else "演出票的座位/影厅常识别不到，可在这里手动填写；留空保存则恢复自动识别。",
            )
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val value = input.text.toString().trim()
                applyEdit {
                    when (field) {
                        // 大卡标题是单行大字，留 24 字上限，再多会挤掉状态胶囊
                        "name" -> it.copy(name = value.take(24))
                        "seat" -> it.copy(seat = value)
                        else -> it.copy(gate = value)
                    }
                }
                Toast.makeText(
                    this,
                    if (value.isEmpty()) "已恢复自动识别" else "$label 已更新",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 演出场景的状态词，与实况卡片保持同一套说法 */
    private fun showStatus(t: Trip, now: Long): String = when {
        t.arriveAt in 1..now -> "已散场"
        t.arriveAt > 0 && now >= t.arriveAt - 10 * 60_000L -> "即将散场"
        now < t.departAt -> "待开场"
        else -> "观影中"
    }

    /** `08车12A号` → `08 车 12A`：票面上车厢与座位是两段信息 */
    private fun prettySeat(raw: String): String {
        val s = raw.trim().removeSuffix("号")
        if (s.isBlank()) return "待确认"
        val m = Regex("^(\\d+)\\s*车\\s*(.+)$").find(s) ?: return s
        return "${m.groupValues[1]} 车 ${m.groupValues[2].trim()}"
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
            showTripHint(e.stackTraceToString().take(1200))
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
            showTripHint("授权日历权限后，这里会显示识别到的行程。")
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
     *
     * 每趟车一行票根：左边一道彩色票根（火车蓝 / 航班红），右边「车次 · 站名 · 时刻 · 座位」。
     * 和大卡是同一套语言，但一屏能列五趟；大卡只负责「此刻这一趟」。
     *
     * 分两段，别让已经坐完的车把要坐的挤出去：
     *  - 上段「进行中 / 即将出行」全量展示，按发车时间升序（最近的在最上面）
     *  - 下段「历史出行」默认折叠成一行，点一下才展开最近 [HISTORY_PAGE] 条
     *
     * 不直接删掉历史：日历扫描窗口是 30 天，本来就有天然上限；而且用户可能在
     * 某趟车上手动改过座位/散场时间，删了等于把他的记录一起抹了。折叠既不占屏，
     * 又能随时回看。
     */
    private fun renderTrips() {
        val (all, rawById) = loadTrips()

        if (all.isEmpty()) {
            showTripHint("未识别到行程。\n用智行 / 12306 / 航旅纵横「添加到日历」，或打开订单页自动抓拍。")
            return
        }

        tripText.visibility = View.GONE
        tripCount.visibility = View.VISIBLE
        tripList.removeAllViews()

        val now = System.currentTimeMillis()
        // 已结束的归历史，其余（含正在车上）留在主列表
        val live = all.filterNot { it.isOver(now) }.sortedBy { it.departAt }
        // 历史按时间倒序：刚坐完的那趟应该在最上面
        val past = all.filter { it.isOver(now) }.sortedByDescending { it.departAt }

        tripCount.text = if (past.isEmpty()) {
            "共 ${live.size} 个行程 · 按发车时间排"
        } else {
            "即将出行 ${live.size} 个 · 历史 ${past.size} 个"
        }

        live.forEach { tripList.addView(buildStub(it, rawById[it.eventId])) }

        if (live.isEmpty()) {
            tripList.addView(noteText("眼下没有进行中或即将出行的行程"))
        }
        if (past.isEmpty()) return

        val header = buildHistoryHeader(past.size).apply {
            setOnClickListener {
                historyExpanded = !historyExpanded
                renderTrips()
            }
            // 整行可点，但视觉上还是那行小字，给个系统水波纹反馈就够了
            val tv = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                setBackgroundResource(tv.resourceId)
            }
        }
        tripList.addView(header)
        if (!historyExpanded) return

        past.take(HISTORY_PAGE).forEach { tripList.addView(buildStub(it, rawById[it.eventId])) }
        if (past.size > HISTORY_PAGE) {
            tripList.addView(noteText("仅显示最近 $HISTORY_PAGE 条，另有 ${past.size - HISTORY_PAGE} 条更早的未展开"))
        }
    }

    /** 「历史出行 N 条  展开 ▾」——整行可点，展开状态跟着 [historyExpanded] */
    private fun buildHistoryHeader(count: Int): View {
        val gap = (14 * resources.displayMetrics.density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, gap, 0, gap / 3)
            addView(
                noteText("历史出行 $count 条").apply {
                    setTextColor(Color.parseColor("#FF9AA0A8"))
                    letterSpacing = 0.06f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                noteText(if (historyExpanded) "收起 ▴" else "展开 ▾").apply {
                    setTextColor(ACCENT)
                },
            )
        }
    }

    /** 列表里的说明文字：空态一句话、历史分组头、折叠提示共用一套样式 */
    private fun noteText(msg: String): TextView = TextView(this).apply {
        text = msg
        textSize = 11f
        setTextColor(Color.parseColor("#FFB6BCC5"))
        setPadding(0, (6 * resources.displayMetrics.density).toInt(), 0, (6 * resources.displayMetrics.density).toInt())
    }

    /** 空态 / 报错：只留一句说明，票根和计数都收起来 */
    private fun showTripHint(msg: String) {
        tripText.visibility = View.VISIBLE
        tripText.text = msg
        tripCount.visibility = View.GONE
        tripList.removeAllViews()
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
                all.filter {
                    // 演示行程不查：演示时刻是「相对现在」编的，拿去查 12306 会落成
                    // 隔天的到达时间，还会在 arrive_auto 里留一堆垃圾键
                    it.eventId >= 0 &&
                        it.kind == TripKind.TRAIN &&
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
                Log.w("MainActivity", "联网核对到达时刻失败: ${t.javaClass.simpleName}", t)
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

    /** 读日历 + 抓拍，去重并贴上 12306 自动查到的到达时间 */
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
            // 演示行程排在最前，且不参与「同车次去重」—— 否则和日历里同名车次撞车时
            // 会被当成重复项丢掉，或者被日历那份的时间覆盖
            .sortedByDescending { it.eventId < 0 }
            .filter { it.eventId < 0 || (it.trainNo to it.departAt) !in seen }
        val all = (parsed + captured)
            // 演示行程不受场景开关限制，否则「预览效果」点完首页大卡还是空的
            .filter { it.eventId < 0 || SceneSwitch.isEnabled(it.kind, this) }
            .map { TripStore.withOverride(it) }
        return all to rawById
    }

    /**
     * 造一根票根条。
     *
     * 三行正文是刻意的：车次（哪一趟）/ 站名（去哪）/ 时刻座位（凭什么上车），
     * 跟真实车票的读法一致，扫一眼就够，不用逐字读。
     */
    private fun buildStub(t: Trip, raw: CalendarRepository.RawEvent?): View {
        val merged = TripStore.merge(t)
        val flight = t.kind == TripKind.FLIGHT
        val show = t.kind == TripKind.SHOW
        val v = layoutInflater.inflate(R.layout.item_trip_stub, tripList, false)

        v.findViewById<TextView>(R.id.stub_no).text = t.trainNo
        v.findViewById<TextView>(R.id.stub_kind).text =
            if (show) "演出" else if (flight) "航班" else "列车"

        // 票根和状态字跟着票种走：火车品牌蓝、航班航司红，已结束的淡下去
        val tint = when {
            merged.status.isFinished -> ColorUtils.setAlphaComponent(
                if (flight) FLIGHT_RED else ACCENT, 60,
            )
            flight -> FLIGHT_RED
            else -> ACCENT
        }
        v.findViewById<View>(R.id.stub_bar).backgroundTintList = ColorStateList.valueOf(tint)
        v.findViewById<TextView>(R.id.stub_status).apply {
            text = if (show) showStatus(t, System.currentTimeMillis()) else merged.status.label
            setTextColor(tint)
        }

        v.findViewById<TextView>(R.id.stub_route).text =
            if (t.fromStation.isNotBlank() && t.toStation.isNotBlank()) {
                "${t.fromStation} → ${t.toStation}"
            } else {
                t.trainNo
            }

        // 第三行：日期 + 起止时刻 + 座位 + 检票/登机口；到达没认出来时用橙色点明
        val detail = SpannableStringBuilder()
        detail.append(DateFormat.format("MM-dd ", t.departAt))
            .append(DateFormat.format("HH:mm", t.departAt))
            .append(" → ")
        if (t.arriveAt > 0) {
            detail.append(DateFormat.format("HH:mm", t.arriveAt))
        } else {
            val start = detail.length
            detail.append("到达未定")
            detail.setSpan(
                ForegroundColorSpan(Color.parseColor("#FFF08C3E")),
                start, detail.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        if (merged.seat.isNotBlank()) detail.append(" · ").append(prettySeat(merged.seat))
        if (merged.gate.isNotBlank()) {
            detail.append(" · ")
                .append(if (show) "影厅 " else if (flight) "登机口 " else "检票口 ")
                .append(merged.gate)
        }
        v.findViewById<TextView>(R.id.stub_detail).text = detail

        // 第四行：日历原文 + 区间诊断。很多渠道只写车次和时刻，座位得靠识屏补，
        // 原文留着才看得出「日历里到底有没有」。
        val rawText = buildString {
            raw?.let {
                append(it.title)
                if (it.description.isNotBlank()) append("　").append(it.description)
                if (it.extra.isNotBlank()) append("　").append(it.extra)
            } ?: append(t.rawTitle)
        }.trim().replace("\n", " ")

        val foot = buildString {
            if (rawText.isNotBlank()) append("原文 ").append(rawText.take(60))
            if (raw != null && raw.end > raw.begin) {
                val mins = (raw.end - raw.begin) / 60_000L
                if (mins in 55..65) {
                    // 1 小时是 12306 写的占位值，与真实车程无关，别当到达时间用
                    if (isNotEmpty()) append("\n")
                    append("日历区间 ")
                        .append(DateFormat.format("HH:mm", raw.begin)).append("–")
                        .append(DateFormat.format("HH:mm", raw.end))
                        .append("　1 小时占位，不作为到达时间")
                }
            }
        }
        v.findViewById<TextView>(R.id.stub_raw).apply {
            text = foot
            visibility = if (foot.isBlank()) View.GONE else View.VISIBLE
            maxLines = if (foot.contains("\n")) 2 else 1
        }

        return v
    }

    companion object {
        private const val REQ_PERMS = 1001
        /** 历史出行一次展开多少条；再多就只提示剩余条数，避免一屏滚不完 */
        private const val HISTORY_PAGE = 20
    }
}
