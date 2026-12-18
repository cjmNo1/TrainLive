package com.xiaoyu.trainlive

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.DatePicker
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.CompoundButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import java.util.Calendar
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import com.xiaoyu.trainlive.net.UpdateChecker
import com.xiaoyu.trainlive.notification.LiveCapsule
import com.xiaoyu.trainlive.extra.ExtraFeature
import com.xiaoyu.trainlive.extra.ExtraLiveRouter
import com.xiaoyu.trainlive.extra.ExtraSwitch
import com.xiaoyu.trainlive.nav.NavLiveManager
import com.xiaoyu.trainlive.nav.NavSwitch
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.util.TripParser
import com.xiaoyu.trainlive.widget.ClockWeatherWidgetProvider
import com.xiaoyu.trainlive.widget.DailyQuoteWidgetProvider
import com.xiaoyu.trainlive.widget.LunarClockWidgetProvider
import com.xiaoyu.trainlive.widget.TripWidgetProvider

/** 插件库条目：只列已实现的组件，preview 为原创绘制的大概样式预览图。 */
private data class WidgetCatalogEntry(
    val category: String,
    val title: String,
    val desc: String,
    val preview: Int,
    val component: ComponentName,
)

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var tripText: TextView
    private lateinit var tripCount: TextView
    private lateinit var tripList: LinearLayout
    private lateinit var startButton: Button
    private lateinit var a11yButton: Button
    private lateinit var notifListenerButton: Button
    private lateinit var exactAlarmButton: Button
    private lateinit var locationButton: Button
    private lateinit var sceneSwitches: Map<TripKind, Switch>
    private lateinit var navSwitch: Switch
    private lateinit var extraSwitches: Map<ExtraFeature, Switch>

    // —— 检查更新 ——
    private val updatePrefs by lazy { getSharedPreferences("trainlive_update", Context.MODE_PRIVATE) }
    /**
     * 正在下载的更新包 id；-1 表示没有在等的下载。
     * 写在 SharedPreferences 里而不是内存：下载中用户切走、Activity 被回收后，
     * 回来还能接着把包装上，不必重下一遍。
     */
    private var pendingDownloadId: Long
        get() = updatePrefs.getLong("pending_dl", -1L)
        set(value) {
            updatePrefs.edit().putLong("pending_dl", value).apply()
        }
    /** 下载完成广播的接收器，onDestroy 时反注册 */
    private var downloadReceiver: BroadcastReceiver? = null
    /** 本次更新流程是否已经引导过「安装未知应用」——避免下完再弹一次同样的窗 */
    private var installGuideShown = false

    // —— 底部页签 ——
    private lateinit var pageTrips: ScrollView
    private lateinit var pageStatus: ScrollView
    private lateinit var pageWidgets: ScrollView
    private lateinit var pageAbout: ScrollView
    private lateinit var tabTrips: LinearLayout
    private lateinit var tabStatus: LinearLayout
    private lateinit var tabWidgets: LinearLayout
    private lateinit var tabAbout: LinearLayout
    private lateinit var widgetCatalogList: LinearLayout

    // —— 首页「当前行程」轮播 ——
    // 一张卡一趟行程，左右滑动切换；卡片由 item_hero_card 动态 inflate，
    // 所有字段都用 root.findViewById 取，互不干扰（同一 id 在不同子树里是安全的）。
    private lateinit var heroPager: HorizontalScrollView
    private lateinit var heroRow: LinearLayout
    private lateinit var heroDots: LinearLayout

    // —— 行程页底部「取件记录」区 ——
    private lateinit var pickupSection: View
    private lateinit var pickupCount: TextView
    private lateinit var pickupList: LinearLayout
    /** 收「取件已归档」广播，刷新记录区；只在 Activity 存活期间注册 */
    private var pickupReceiver: BroadcastReceiver? = null

    /** 轮播里正在展示的行程，顺序即页序（未结束的行程，按发车时间升序） */
    private var heroTrips: List<Trip> = emptyList()
    /** 当前页索引，重建轮播后用它把位置还原 */
    private var heroIndex = 0
    /** 滚动停止 140ms 后吸附到最近一张卡；fling 过程中一直被重置 */
    private val snapHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val snapRunnable = Runnable { snapToNearest() }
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
        applySystemBarAppearance()
        TripStore.init(applicationContext)

        statusText = findViewById(R.id.status_text)
        tripText = findViewById(R.id.trip_text)
        tripCount = findViewById(R.id.trip_count)
        tripList = findViewById(R.id.trip_list)
        pickupSection = findViewById(R.id.pickup_section)
        pickupCount = findViewById(R.id.pickup_count)
        pickupList = findViewById(R.id.pickup_list)
        startButton = findViewById(R.id.start_button)
        a11yButton = findViewById(R.id.btn_a11y)
        notifListenerButton = findViewById(R.id.btn_notif_listener)
        exactAlarmButton = findViewById(R.id.btn_exact_alarm)
        locationButton = findViewById(R.id.btn_location)

        sceneSwitches = mapOf(
            TripKind.TRAIN to findViewById(R.id.switch_train),
            TripKind.FLIGHT to findViewById(R.id.switch_flight),
            TripKind.SHOW to findViewById(R.id.switch_show),
        )
        navSwitch = findViewById(R.id.switch_nav)
        extraSwitches = mapOf(
            ExtraFeature.CODE to findViewById(R.id.switch_code),
        )
        // 四页签 + 轮播容器
        pageTrips = findViewById(R.id.page_trips)
        pageStatus = findViewById(R.id.page_status)
        pageWidgets = findViewById(R.id.page_widgets)
        pageAbout = findViewById(R.id.page_about)
        tabTrips = findViewById(R.id.tab_trips)
        tabStatus = findViewById(R.id.tab_status)
        tabWidgets = findViewById(R.id.tab_widgets)
        tabAbout = findViewById(R.id.tab_about)
        widgetCatalogList = findViewById(R.id.widget_catalog_list)
        heroPager = findViewById(R.id.hero_pager)
        heroRow = findViewById(R.id.hero_row)
        heroDots = findViewById(R.id.hero_dots)

        tabTrips.setOnClickListener { switchTab(0) }
        tabStatus.setOnClickListener { switchTab(1) }
        tabWidgets.setOnClickListener { switchTab(2) }
        tabAbout.setOnClickListener { switchTab(3) }
        setupHeroPager()
        renderWidgetCatalog()
        applyTabBarInsets()
        switchTab(0)
        // 引导页看完后直接落到状态页，方便顺手把三项权限开了
        if (intent.getBooleanExtra("open_status", false)) switchTab(1)
        // 桌面添加成功后的回调落回插件库，方便继续挑下一个
        if (intent.getBooleanExtra("open_widgets", false)) switchTab(2)

        // 关于页：版本号取自 PackageInfo，不依赖 buildConfig（AGP 8 默认关掉了它）
        val ver = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty()
        findViewById<TextView>(R.id.about_version).text = "v$ver"
        findViewById<TextView>(R.id.about_current).text = "v$ver"
        findViewById<TextView>(R.id.about_github).setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITEE_URL))) }
                .onFailure { Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show() }
        }
        findViewById<TextView>(R.id.btn_check_update).setOnClickListener { checkUpdate(ver) }
        findViewById<View>(R.id.welcome_replay).setOnClickListener {
            startActivity(Intent(this, WelcomeActivity::class.java).putExtra("force", true))
        }
        registerDownloadReceiver()
        // 先恢复上次的开关状态，再挂监听
        sceneSwitches.forEach { (kind, sw) -> sw.isChecked = SceneSwitch.isEnabled(kind, this) }
        navSwitch.isChecked = NavSwitch.isEnabled(this)
        extraSwitches.forEach { (feature, sw) -> sw.isChecked = ExtraSwitch.isEnabled(this, feature) }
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
        // 导航实况是独立一条链路：不走日历/闹钟，只跟着高德导航通知走
        navSwitch.setOnCheckedChangeListener { _, checked ->
            if (switchesInitializing) return@setOnCheckedChangeListener
            NavSwitch.setEnabled(this, checked)
            if (!checked) NavLiveManager.stop()
            Toast.makeText(
                this,
                if (checked) "导航实况已开启，高德开始导航后自动亮起" else "导航实况已关闭",
                Toast.LENGTH_SHORT,
            ).show()
            refreshStatus()
        }
        extraSwitches.forEach { (feature, sw) ->
            sw.setOnCheckedChangeListener { _, checked ->
                if (switchesInitializing) return@setOnCheckedChangeListener
                ExtraSwitch.setEnabled(this, feature, checked)
                ExtraLiveRouter.onSwitchChanged(this, feature, checked)
                Toast.makeText(
                    this,
                    "${feature.label}已${if (checked) "开启" else "关闭"}",
                    Toast.LENGTH_SHORT,
                ).show()
                refreshStatus()
            }
        }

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
        // 天气插件定位：单独申请，授权后立刻拉真实天气；已授权则直接刷新一次
        locationButton.setOnClickListener { onLocationClicked() }
        // 诊断入口隐藏：关于页双击版本号才打开（普通用户不会看到「诊断」按钮）
        val aboutVersion = findViewById<TextView>(R.id.about_version)
        val diagTap = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent): Boolean = true
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                com.xiaoyu.trainlive.diag.DiagnosticsActivity.start(this@MainActivity)
                return true
            }
        })
        aboutVersion.setOnTouchListener { _, event -> diagTap.onTouchEvent(event) }
        refreshStatus()

        // —— 取件记录区 ——
        findViewById<View>(R.id.pickup_all_done).setOnClickListener {
            com.xiaoyu.trainlive.extra.CodeLiveManager.markAllPicked(this)
        }
        registerPickupReceiver()
        // 进程重启后把常驻取件卡补回来（通知不会自己恢复）
        com.xiaoyu.trainlive.extra.CodeLiveManager.restoreOnLaunch(this)
        renderPickups()
        if (intent.getBooleanExtra(EXTRA_OPEN_PICKUPS, false)) scrollToPickups()
    }

    // ==================== 底部页签 ====================

    /** 引导页结束后 MainActivity 可能已经在栈里，这时 extra 走 onNewIntent 而不是 onCreate */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_status", false)) switchTab(1)
        if (intent.getBooleanExtra(EXTRA_OPEN_PICKUPS, false)) {
            switchTab(0)
            renderPickups()
            scrollToPickups()
        }
    }

    private fun switchTab(index: Int) {
        pageTrips.visibility = if (index == 0) View.VISIBLE else View.GONE
        pageStatus.visibility = if (index == 1) View.VISIBLE else View.GONE
        pageWidgets.visibility = if (index == 2) View.VISIBLE else View.GONE
        pageAbout.visibility = if (index == 3) View.VISIBLE else View.GONE
        // 选中态交给 selector（res/color/tab_tint）：ViewGroup 会把 selected 分发给子 View，
        // 图标和文字一起变色，不用逐个 setTextColor / setImageTintList
        tabTrips.isSelected = index == 0
        tabStatus.isSelected = index == 1
        tabWidgets.isSelected = index == 2
        tabAbout.isSelected = index == 3
        // 权限可能在系统设置里刚改过，切到状态页时重新判一次，别显示上次的旧结论
        if (index == 1) refreshStatus()
    }

    // ==================== 插件库 ====================
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 只列已实现的组件，每张卡片带一张大概样式的预览图。 */
    private fun renderWidgetCatalog() {
        widgetCatalogList.removeAllViews()
        val entries = listOf(
            WidgetCatalogEntry("出行", "行程实况卡", "下一趟车次 / 航班、进度与到站倒计时，随行程自动更新", R.drawable.preview_trip, ComponentName(this, TripWidgetProvider::class.java)),
            WidgetCatalogEntry("工具", "时钟天气", "大时钟 + 农历 + 7 列日期天气，真实定位与 Open-Meteo", R.drawable.preview_clock_weather, ComponentName(this, ClockWeatherWidgetProvider::class.java)),
            WidgetCatalogEntry("工具", "农历时钟", "白卡天气 + 蓝时钟 + 农历条，原创矢量气球插画", R.drawable.preview_lunar_clock, ComponentName(this, LunarClockWidgetProvider::class.java)),
            WidgetCatalogEntry("美化", "每日一句", "摆烂 / 励志 / 双语 / 极简 / 赛博五款原创风格，点按切换", R.drawable.preview_daily_quote, ComponentName(this, DailyQuoteWidgetProvider::class.java)),
        )

        var lastCategory: String? = null
        entries.forEach { entry ->
            if (entry.category != lastCategory) {
                val header = TextView(this).apply {
                    text = entry.category
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    setPadding(dp(2), if (lastCategory == null) dp(2) else dp(18), dp(2), dp(2))
                }
                widgetCatalogList.addView(header)
                lastCategory = entry.category
            }
            widgetCatalogList.addView(buildWidgetCard(entry))
        }
    }

    /** 横向卡片：左侧预览缩略图，右侧标题 / 描述 / 添加，留白更松。 */
    private fun buildWidgetCard(entry: WidgetCatalogEntry): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        // 左：预览缩略图（固定 160×80，2:1；PNG 与框同比例，CENTER_CROP 等比例铺满不裁内容；
        // 用 outline 把整张缩略图裁成圆角，像真机插件卡一样四角圆润）。
        card.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(160), dp(80))
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = null
            setImageResource(entry.preview)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                }
            }
        })
        // 右：标题 + 描述 + 添加
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { marginStart = dp(14) }
            addView(TextView(this@MainActivity).apply {
                text = entry.title
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            })
            addView(TextView(this@MainActivity).apply {
                text = entry.desc
                textSize = 11.5f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                setPadding(0, dp(5), 0, 0)
            })
            addView(TextView(this@MainActivity).apply {
                text = "添加到桌面"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_demo_chip)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(9) }
                setOnClickListener { pinWidget(entry.component, entry.title) }
            })
        })
        return card
    }

    /** 系统支持就直接请求桌面添加；不支持时给出长按桌面的路径。 */
    private fun pinWidget(component: ComponentName, label: String) {
        val mgr = AppWidgetManager.getInstance(this)
        if (!mgr.isRequestPinAppWidgetSupported()) {
            showWidgetGuide(label)
            return
        }
        val callback = PendingIntent.getActivity(
            this, 9300,
            Intent(this, MainActivity::class.java).putExtra("open_widgets", true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val ok = runCatching { mgr.requestPinAppWidget(component, null, callback) }.getOrDefault(false)
        if (ok) {
            Toast.makeText(this, "已请求桌面添加「$label」，请在桌面确认", Toast.LENGTH_LONG).show()
        } else {
            showWidgetGuide(label)
        }
    }

    private fun showWidgetGuide(label: String) {
        AlertDialog.Builder(this)
            .setTitle("把「$label」放到桌面")
            .setMessage("1. 长按桌面空白处\n2. 选「小组件 / 窗口小部件」\n3. 找到「行程实况」并拖入「$label」")
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * 底部页签让开导航栏，页面让开状态栏。
     *
     * targetSdk 35 在 Android 15+ 强制 edge-to-edge，系统不再自动给内容留出状态栏与
     * 导航栏；不补这段，页签会被手势条压住、标题会顶到状态栏上。非 edge-to-edge
     * 的机型 insets 为 0，等于什么都没做。
     */
    private fun applyTabBarInsets() {
        val bar = findViewById<View>(R.id.tab_bar)
        ViewCompat.setOnApplyWindowInsetsListener(bar) { v, insets ->
            val systemBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            // 在原 12dp 基础上再留 18dp：Flyme 的 navigationBars inset 常为 0，
            // 直接 setPadding(bottom) 会把底栏的自身余量抹掉，看起来贴着屏幕底边。
            val extraBottom = (12 * resources.displayMetrics.density).toInt()
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, systemBottom + extraBottom)
            insets
        }
        val pages = findViewById<android.widget.FrameLayout>(R.id.page_container)
        ViewCompat.setOnApplyWindowInsetsListener(pages) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            // 底栏真正悬浮：内容铺满到屏幕底，滚动时从半透明胶囊下方穿过；
            // 底部让位交给各 ScrollView 的 paddingBottom + clipToPadding=false 处理，
            // 这里只让开状态栏顶部。
            v.setPadding(0, top, 0, 0)
            insets
        }
    }

    /**
     * 显式同步系统栏图标明暗：Flyme 对主题的 windowLightStatusBar 支持不完整，
     * 深色下状态栏图标会保持深灰，这里按当前 uiMode 强制刷一次。
     */
    private fun applySystemBarAppearance() {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
    }

    /** 滚动停止 140ms 后吸附到最近一张卡；fling 途中每次滚动变化都会把计时重置 */
    private fun setupHeroPager() {
        heroPager.setOnScrollChangeListener { _, _, _, _, _ ->
            snapHandler.removeCallbacks(snapRunnable)
            snapHandler.postDelayed(snapRunnable, 140)
        }
    }

    override fun onDestroy() {
        // 吸附定时器可能还挂着；Activity 走了就取消，别让它在销毁后回调
        snapHandler.removeCallbacks(snapRunnable)
        downloadReceiver?.let { runCatching { unregisterReceiver(it) } }
        downloadReceiver = null
        pickupReceiver?.let { runCatching { unregisterReceiver(it) } }
        pickupReceiver = null
        super.onDestroy()
    }

    // ==================== 检查更新 ====================
    // 只查 Gitee 的 releases 列表：不注册、不上报，点一次查一次。

    /** 点「检查更新」：后台查最新 Release，有新版本就弹窗 */
    private fun checkUpdate(currentVersion: String) {
        val btn = findViewById<TextView>(R.id.btn_check_update)
        val hint = findViewById<TextView>(R.id.about_update_hint)
        btn.isEnabled = false
        btn.text = "检查中…"
        hint.text = "正在查 Gitee…"

        Thread {
            val r = UpdateChecker.check(currentVersion)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btn.isEnabled = true
                btn.text = "检查更新"
                when (r) {
                    is UpdateChecker.Result.UpToDate -> {
                        hint.text = "已是最新版本"
                        Toast.makeText(this, "已经是最新版本 v$currentVersion", Toast.LENGTH_SHORT).show()
                    }
                    is UpdateChecker.Result.Failed -> {
                        hint.text = "没查成，待会儿再试"
                        Toast.makeText(this, r.message, Toast.LENGTH_SHORT).show()
                    }
                    is UpdateChecker.Result.Newer -> {
                        hint.text = "发现新版本 ${r.info.tag}"
                        showUpdateDialog(r.info, currentVersion)
                    }
                }
            }
        }.start()
    }

    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo, currentVersion: String) {
        val meta = buildString {
            append("当前 v").append(currentVersion)
            append("   ·   最新 ").append(info.tag)
            UpdateChecker.sizeText(info.apkSize).takeIf { it.isNotEmpty() }?.let { append("   ·   ").append(it) }
            if (info.publishedAt.isNotEmpty()) append("   ·   ").append(info.publishedAt)
        }
        val body = info.notes.ifBlank { "这次没写更新说明，去 Release 页面看提交记录吧。" }

        val dialog = AlertDialog.Builder(this)
            .setTitle("发现新版本 ${info.tag}")
            .setMessage("$meta\n\n" + plainNotes(body, 700))
            .setPositiveButton(if (info.apkUrl != null) "下载并安装" else "去 Release 页") { _, _ ->
                if (info.apkUrl != null) downloadApk(info) else openUrl(info.pageUrl)
            }
            .setNeutralButton("去 Gitee", null)
            .setNegativeButton("稍后", null)
            .create()
        dialog.setOnShowListener {
            // 「去 Gitee」只是看一眼，不关窗——回来还能接着点下载
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { openUrl(info.pageUrl) }
        }
        dialog.show()
    }

    /** Release 说明是 Markdown：去掉标题井号与加粗星号，超长截断，弹窗里别糊成一团 */
    private fun plainNotes(md: String, max: Int): String {
        val t = md
            .replace("```", "")
            .replace("**", "")
            .replace("`", "")
            .replace(Regex("(?m)^#{1,6}\\s*"), "")
            .replace(Regex("(?m)^\\s*[-*+]\\s+"), "· ")
            .replace(Regex("(?m)^\\s*---\\s*$"), "")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        return if (t.length <= max) t else t.take(max).trimEnd() + "\n…（余下见 Release 页面）"
    }

    /** 走系统 DownloadManager 下到「下载」目录，下完自动唤起安装器 */
    private fun downloadApk(info: UpdateChecker.UpdateInfo) {
        val url = info.apkUrl
        if (url == null) {
            openUrl(info.pageUrl)
            return
        }
        val dm = getSystemService(DownloadManager::class.java)
        if (dm == null) {
            openUrl(url)
            return
        }
        val fileName = "TrainLive-${info.version}.apk"

        // 上一份已经下过就别重复下：下完的直接装，还在下的就等着
        val existId = pendingDownloadId
        if (existId > 0) {
            when (queryDownload(dm, existId).first) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    installDownloaded(existId)
                    return
                }
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_PAUSED,
                -> {
                    Toast.makeText(this, "更新包正在下载，下完会自动弹安装", Toast.LENGTH_SHORT).show()
                    return
                }
                else -> Unit
            }
        }

        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("TrainLive ${info.tag}")
            .setDescription("正在下载更新包…")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)

        pendingDownloadId = runCatching { dm.enqueue(req) }.getOrElse {
            Log.w("MainActivity", "DownloadManager 入队失败", it)
            Toast.makeText(this, "下载没起来，改用浏览器", Toast.LENGTH_SHORT).show()
            openUrl(url)
            return
        }
        Toast.makeText(this, "正在下载 $fileName，下完自动弹安装", Toast.LENGTH_SHORT).show()
        // 新一轮更新流程：安装前的权限引导允许再弹一次
        installGuideShown = false
    }

    private fun registerDownloadReceiver() {
        if (downloadReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id <= 0 || id != pendingDownloadId) return
                pendingDownloadId = -1L
                installDownloaded(id)
            }
        }
        downloadReceiver = r
        runCatching {
            ContextCompat.registerReceiver(
                this, r, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure { Log.w("MainActivity", "下载完成广播注册失败", it) }
    }

    /** 回前台时补查一次下载结果：Activity 被回收期间收到的完成广播是没人接的 */
    private fun resumePendingDownload() {
        val id = pendingDownloadId
        if (id <= 0) return
        val dm = getSystemService(DownloadManager::class.java) ?: return
        val (status, reason) = queryDownload(dm, id)
        when (status) {
            DownloadManager.STATUS_SUCCESSFUL -> installDownloaded(id)
            DownloadManager.STATUS_FAILED -> {
                pendingDownloadId = -1
                Toast.makeText(this, "更新包下载失败（${reasonText(reason)}），去 Release 页面手动下", Toast.LENGTH_LONG).show()
            }
            // 还在下 / 暂停中：等完成广播，不打扰
            else -> Unit
        }
    }

    private fun queryDownload(dm: DownloadManager, id: Long): Pair<Int, Int> = runCatching {
        val c = dm.query(DownloadManager.Query().setFilterById(id))
        try {
            if (!c.moveToFirst()) return@runCatching -1 to 0
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val reason = c.getColumnIndex(DownloadManager.COLUMN_REASON).takeIf { it >= 0 }
                ?.let { c.getInt(it) } ?: 0
            status to reason
        } finally {
            c.close()
        }
    }.getOrDefault(-1 to 0)

    private fun reasonText(reason: Int): String = when (reason) {
        DownloadManager.ERROR_FILE_ERROR -> "文件写入失败"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "存储空间不够"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "传输中断"
        DownloadManager.ERROR_CANNOT_RESUME -> "无法继续下载"
        DownloadManager.ERROR_UNKNOWN -> "未知原因"
        else -> "错误码 $reason"
    }

    private fun installDownloaded(id: Long) {
        val dm = getSystemService(DownloadManager::class.java) ?: return
        val (status, reason) = queryDownload(dm, id)
        if (status != DownloadManager.STATUS_SUCCESSFUL) {
            if (status == DownloadManager.STATUS_FAILED) {
                pendingDownloadId = -1
                Toast.makeText(this, "更新包没下完（${reasonText(reason)}），去 Release 页面手动下载", Toast.LENGTH_LONG).show()
            }
            return
        }
        // 权限没开：引导窗弹过一次就够，id 留着——用户从设置页回来 onResume 会自动续上安装
        if (!ensureInstallPermission()) return
        pendingDownloadId = -1

        val uri = dm.getUriForDownloadedFile(id)
        if (uri == null) {
            Toast.makeText(this, "找不到下载好的文件，去「下载」里手动装", Toast.LENGTH_LONG).show()
            return
        }
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(i) }.onFailure {
            Log.w("MainActivity", "唤起安装器失败", it)
            Toast.makeText(this, "没能唤起安装器，去「下载」里手动装", Toast.LENGTH_LONG).show()
        }
    }

    /** Android 8+ 装 apk 要「安装未知应用」授权，缺了就引导去开 */
    private fun ensureInstallPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (packageManager.canRequestPackageInstalls()) return true
        if (installGuideShown) {
            Toast.makeText(this, "还得在系统设置里允许「安装未知应用」，才能装上更新包", Toast.LENGTH_LONG).show()
            return false
        }
        installGuideShown = true
        AlertDialog.Builder(this)
            .setTitle("还要开一个开关")
            .setMessage("系统要求先允许本应用「安装未知应用」，才能装上更新包。下载已经在进行，开完开关回来再点一次即可。")
            .setPositiveButton("去开启") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                    )
                }.onFailure { Toast.makeText(this, "没找到对应的设置页，请手动在系统设置里搜「安装未知应用」", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("稍后", null)
            .show()
        return false
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show() }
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
        resumePendingDownload()
        renderPickups()
    }

    // ==================== 取件记录区（行程页底部） ====================

    /** 收归档广播：从通知卡点「已取件」后前台 Activity 也跟着刷记录区 */
    private fun registerPickupReceiver() {
        if (pickupReceiver != null) return
        pickupReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == ACTION_REFRESH_PICKUPS) renderPickups()
            }
        }
        val filter = IntentFilter(ACTION_REFRESH_PICKUPS)
        ContextCompat.registerReceiver(
            this, pickupReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /** 渲染行程页的取件记录：待取在前（橙码 + 已取件按钮），历史在后（灰删除线） */
    private fun renderPickups() {
        val store = com.xiaoyu.trainlive.data.PickupStore
        store.prune(this)
        val pending = store.pending(this)
        val history = store.history(this)
        if (pending.isEmpty() && history.isEmpty()) {
            pickupSection.visibility = View.GONE
            return
        }
        pickupSection.visibility = View.VISIBLE
        pickupCount.text = if (pending.isEmpty()) "已全部取件" else "待取 ${pending.size} 批"
        pickupList.removeAllViews()

        if (pending.isNotEmpty()) {
            pending.forEach { b -> pickupList.addView(buildPickupRow(b, picked = false)) }
        }
        if (history.isNotEmpty()) {
            val head = TextView(this).apply {
                text = "已取件 · 历史（保留 7 天）"
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                val pad = (2 * resources.displayMetrics.density).toInt()
                setPadding(4, (14 * resources.displayMetrics.density).toInt(), 4, pad)
            }
            pickupList.addView(head)
            history.take(5).forEach { b -> pickupList.addView(buildPickupRow(b, picked = true)) }
        }
    }

    /** 一条取件记录行；已归档的置灰 + 删除线 + 去掉按钮 */
    private fun buildPickupRow(
        b: com.xiaoyu.trainlive.data.PickupStore.Batch,
        picked: Boolean,
    ): View {
        val v = layoutInflater.inflate(R.layout.item_pickup_row, pickupList, false)
        val source = v.findViewById<TextView>(R.id.pkrow_source)
        val codes = v.findViewById<TextView>(R.id.pkrow_codes)
        val time = v.findViewById<TextView>(R.id.pkrow_time)
        val action = v.findViewById<TextView>(R.id.pkrow_action)
        val icon = v.findViewById<TextView>(R.id.pkrow_icon)

        source.text = "${b.source} · ${b.store}"
        codes.text = b.displayCodes
        val ts = if (picked && b.pickedAt > 0) b.pickedAt else b.receivedAt
        time.text = DateFormat.format("MM-dd HH:mm", ts).toString()

        val ink = ContextCompat.getColor(this, R.color.text_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        val orange = ContextCompat.getColor(this, R.color.accent)
        if (picked) {
            icon.text = "✓"
            source.setTextColor(secondary)
            codes.setTextColor(secondary)
            source.paint.isStrikeThruText = true
            codes.paint.isStrikeThruText = true
            action.visibility = View.GONE
        } else {
            icon.text = "📦"
            source.setTextColor(ink)
            codes.setTextColor(orange)
            action.setTextColor(orange)
            action.setOnClickListener {
                com.xiaoyu.trainlive.extra.CodeLiveManager.markPicked(this, b.id)
                renderPickups()
            }
        }
        return v
    }

    /** 通知点「查看全部」进来后，滚到行程页底部的取件记录区 */
    private fun scrollToPickups() {
        pageTrips.post {
            val section = findViewById<View>(R.id.pickup_section)
            if (section.visibility == View.VISIBLE) {
                pageTrips.smoothScrollTo(0, section.top)
            }
        }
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

    /** 天气插件定位授权：粗定位即可，授权后立即拉真实天气 */
    private fun onLocationClicked() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            (application as TrainLiveApp).refreshClockWeather()
            Toast.makeText(this, "已授权，正在刷新天气", Toast.LENGTH_SHORT).show()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION,
            )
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
        } else if (requestCode == REQ_PERMS) {
            Toast.makeText(this, "权限被拒绝，无法读取日历行程", Toast.LENGTH_LONG).show()
        } else if (requestCode == REQ_LOCATION) {
            val ok = grantResults.isNotEmpty() && grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            if (ok) {
                Toast.makeText(this, "定位已授权，正在刷新天气", Toast.LENGTH_SHORT).show()
                (application as TrainLiveApp).refreshClockWeather()
                refreshStatus()
            } else {
                Toast.makeText(this, "未授权定位，天气将显示上次结果", Toast.LENGTH_LONG).show()
            }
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
    private fun buildHeroCarousel() {
        val trips = runCatching { loadTrips().first }.getOrDefault(emptyList())
        val now = System.currentTimeMillis()

        // 轮播只放还没结束的行程（正在路上 / 待发车），按发车时间升序 ——
        // 已经在车上的那一趟 departAt 最早，自然排在第一张。历史进下面的清单，不占轮播。
        heroTrips = trips.filter { !it.isOver(now) }.sortedBy { it.departAt }
        heroIndex = heroIndex.coerceIn(0, (heroTrips.size - 1).coerceAtLeast(0))

        heroRow.removeAllViews()
        val step = cardStep()
        val cardWidth = step - gapPx()

        if (heroTrips.isEmpty()) {
            heroRow.addView(
                buildHeroCard(null, now),
                LinearLayout.LayoutParams(cardWidth, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        } else {
            heroTrips.forEachIndexed { i, t ->
                val lp = LinearLayout.LayoutParams(cardWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                // 用 marginStart 而不是在每张卡上都加 marginEnd，否则最后一张后面会多一段空白
                if (i > 0) lp.marginStart = gapPx()
                heroRow.addView(buildHeroCard(t, now), lp)
            }
        }
        refreshDots()

        // 重建后把滚动位置还原到原来那一页（编辑字段会触发整页刷新，不能跳回第一张）
        val settleTo = if (heroTrips.isEmpty()) 0 else heroIndex * step
        heroPager.post { heroPager.scrollTo(settleTo, 0) }
    }

    /** 一张卡一趟行程；[trip] 为 null 时渲染「还没有行程」的占位卡 */
    private fun buildHeroCard(trip: Trip?, now: Long): View {
        val v = layoutInflater.inflate(R.layout.item_hero_card, heroRow, false)
        val heroIcon = v.findViewById<ImageView>(R.id.hero_icon)
        val heroNo = v.findViewById<TextView>(R.id.hero_no)
        val heroKind = v.findViewById<TextView>(R.id.hero_kind)
        val heroStatus = v.findViewById<TextView>(R.id.hero_status)
        val heroSeat = v.findViewById<TextView>(R.id.hero_seat)
        val heroSeatLabel = v.findViewById<TextView>(R.id.hero_seat_label)
        val heroRemain = v.findViewById<TextView>(R.id.hero_remain)
        val heroRemainLabel = v.findViewById<TextView>(R.id.hero_remain_label)
        val heroGate = v.findViewById<TextView>(R.id.hero_gate)
        val heroGateLabel = v.findViewById<TextView>(R.id.hero_gate_label)
        val heroFrom = v.findViewById<TextView>(R.id.hero_from)
        val heroDep = v.findViewById<TextView>(R.id.hero_dep)
        val heroTo = v.findViewById<TextView>(R.id.hero_to)
        val heroArr = v.findViewById<TextView>(R.id.hero_arr)
        val heroTrack = v.findViewById<ProgressBar>(R.id.hero_track)
        val heroEmpty = v.findViewById<TextView>(R.id.hero_empty)

        if (trip == null) {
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
            return v
        }
        heroEmpty.visibility = View.GONE

        val merged = TripStore.merge(trip)
        val flight = trip.kind == TripKind.FLIGHT
        val show = trip.kind == TripKind.SHOW
        // App 里不跟状态换色（v1.12.1）：
        // 通知卡片早就把这个毛病改掉了，首页大卡却还在按状态跳色 —— 同一趟车刷新两次，
        // 色块从橙变蓝再变绿，看着像换了个应用。这里和卡片保持同一套分工：
        // 颜色只做品牌，状态交给胶囊里那两个字说。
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

        v.setBackgroundResource(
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
        // 可编辑字段的下划线与点按/长按分发绑在这一张卡自己的行程上
        bindCardEditing(v, trip)
        return v
    }

    // ==================== 轮播：吸附与指示点 ====================

    /** 一页的跨度 = 卡宽（屏宽 - 左右各 20dp）+ 卡间距 10dp */
    private fun cardStep(): Int {
        val d = resources.displayMetrics.density
        return (resources.displayMetrics.widthPixels - (40 * d).toInt()) + gapPx()
    }

    private fun gapPx(): Int = (10 * resources.displayMetrics.density).toInt()

    /**
     * 手指离开后吸附到最近一张。
     *
     * 不用 ViewPager2 是为了不引入新依赖（离线构建是硬约束），而且这里只有两三张卡，
     * HorizontalScrollView + 定时吸附足够。定时器在每次滚动变化时被重置，
     * 所以 fling 还没停就不会抢着吸附。
     */
    private fun snapToNearest() {
        if (heroTrips.size <= 1) return
        val step = cardStep()
        if (step <= 0) return
        val idx = ((heroPager.scrollX + step / 2) / step).coerceIn(0, heroTrips.lastIndex)
        if (idx != heroIndex) {
            heroIndex = idx
            refreshDots()
        }
        val target = idx * step
        // 已经在目标位置就别再 smoothScroll，否则会自己触发自己、反复微调
        if (kotlin.math.abs(heroPager.scrollX - target) > 2) heroPager.smoothScrollTo(target, 0)
    }

    /** 指示点：一张卡时隐藏，选中那颗是品牌蓝、略大一点 */
    private fun refreshDots() {
        heroDots.removeAllViews()
        if (heroTrips.size <= 1) {
            heroDots.visibility = View.GONE
            return
        }
        heroDots.visibility = View.VISIBLE
        val d = resources.displayMetrics.density
        heroTrips.indices.forEach { i ->
            val on = i == heroIndex
            val size = ((if (on) 7 else 6) * d).toInt()
            val dot = View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = size / 2f
                    setColor(if (on) ACCENT else Color.parseColor("#FFD3D8E0"))
                }
            }
            val lp = LinearLayout.LayoutParams(size, size)
            if (i > 0) lp.marginStart = (5 * d).toInt()
            heroDots.addView(dot, lp)
        }
    }

    // ==================== 大卡字段手动校正 ====================
    // 演出：名称 / 开始 / 散场 / 座位 / 影厅；航班：落地时间。
    // 火车的发车时刻不开放编辑：12306 的时间直接可信，开放后反而容易被误点改掉。
    // 到达同样不开放（由 12306 时刻表核对）。

    /** 当前大卡是否允许编辑某个字段；顺便决定是否显示「可点按改」的虚线提示 */
    private fun editable(t: Trip?, field: String): Boolean {
        val trip = t ?: return false
        return when (field) {
            "name" -> trip.kind == TripKind.SHOW
            // 「开始 / 散场」两个大字只在演出场景存在；火车/航班的大字是站名，不挂点击
            "startBig", "endBig" -> trip.kind == TripKind.SHOW
            // 开始时间只有演出可改；火车/航班的发车时间以 12306/航司为准，不给编辑
            "depart" -> trip.kind == TripKind.SHOW
            "arrive" -> trip.kind == TripKind.SHOW || trip.kind == TripKind.FLIGHT
            "seat", "gate" -> trip.kind == TripKind.SHOW
            else -> false
        }
    }

    /** 给可编辑字段加下划线提示；点按编辑、长按清除恢复自动。一张卡各绑各的行程 */
    private fun markEditable(tv: TextView, trip: Trip, field: String) {
        val ok = editable(trip, field)
        tv.paintFlags = if (ok) tv.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                        else tv.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
        if (ok) {
            tv.setOnClickListener { editField(trip, field) }
            tv.setOnLongClickListener { clearField(trip, field) }
        } else {
            // 不可编辑的字段彻底摘掉点按/长按，别让无障碍把它当按钮念出来
            tv.setOnClickListener(null)
            tv.setOnLongClickListener(null)
            tv.isClickable = false
            tv.isLongClickable = false
        }
    }

    /** 一张卡上的全部可编辑点：标题 / 开始 / 散场 / 座位 / 影厅 */
    private fun bindCardEditing(root: View, trip: Trip) {
        markEditable(root.findViewById(R.id.hero_no), trip, "name")
        markEditable(root.findViewById(R.id.hero_dep), trip, "depart")
        markEditable(root.findViewById(R.id.hero_arr), trip, "arrive")
        markEditable(root.findViewById(R.id.hero_seat), trip, "seat")
        markEditable(root.findViewById(R.id.hero_gate), trip, "gate")
        // 演出时「开始 / 散场」两个大字本身也可点改；火车/航班时它们是站名，不挂点击
        val from = root.findViewById<TextView>(R.id.hero_from)
        val to = root.findViewById<TextView>(R.id.hero_to)
        if (trip.kind == TripKind.SHOW) {
            from.setOnClickListener { editField(trip, "depart") }
            to.setOnClickListener { editField(trip, "arrive") }
        } else {
            from.setOnClickListener(null)
            to.setOnClickListener(null)
            from.isClickable = false
            to.isClickable = false
        }
    }

    /** 编辑后的落库 + 联动：重排闹钟、重排服务、刷新界面 */
    private fun applyEdit(trip: Trip, mutate: (TripEdit) -> TripEdit) {
        val cur = TripPrefs.getEdit(trip.eventId, this) ?: TripEdit(trip.eventId)
        TripPrefs.setEdit(mutate(cur), this)
        TripAlarmScheduler.rescheduleAll(this)
        TripAlarmScheduler.startIfActive(this)
        refreshStatus()
    }

    private fun editField(trip: Trip, field: String) {
        if (!editable(trip, field)) return
        when (field) {
            "name" -> editText(trip, field, "演出名称", trip.trainNo)
            "depart", "arrive" -> editTime(trip, field)
            "seat" -> editText(trip, field, "座位", trip.seat)
            "gate" -> editText(trip, field, "影厅", trip.gate)
        }
    }

    private fun clearField(trip: Trip, field: String): Boolean {
        if (!editable(trip, field)) return false
        when (field) {
            "name" -> applyEdit(trip) { it.copy(name = "") }
            "depart" -> applyEdit(trip) { it.copy(departAt = 0L) }
            "arrive" -> applyEdit(trip) { it.copy(arriveAt = 0L) }
            "seat" -> applyEdit(trip) { it.copy(seat = "") }
            "gate" -> applyEdit(trip) { it.copy(gate = "") }
        }
        Toast.makeText(this, "已恢复自动识别", Toast.LENGTH_SHORT).show()
        return true
    }

    /**
     * 时间校正：日期 + 时:分 一起选。
     *
     * 只让选时:分是不够的 —— 12306「添加到日历」有的版本会把日期整整写错一天
     * （12/27 07:30 的车落成 12/26 03:30–07:30），日期选不了就只能干看着。
     */
    private fun editTime(trip: Trip, field: String) {
        val isStart = field == "depart"
        val label = when {
            field == "arrive" -> if (trip.kind == TripKind.SHOW) "散场" else "落地"
            trip.kind == TripKind.SHOW -> "开场"
            else -> "发车"
        }
        val currentMs = if (isStart) trip.departAt else trip.arriveAt
        val baseMs = if (currentMs > 0) currentMs else System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = baseMs }

        val datePicker = DatePicker(this).apply {
            init(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)) { _, _, _, _ -> }
        }
        val timePicker = TimePicker(this).apply {
            setIs24HourView(true)
            hour = cal.get(Calendar.HOUR_OF_DAY)
            minute = cal.get(Calendar.MINUTE)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(datePicker)
            addView(timePicker)
        }

        AlertDialog.Builder(this)
            .setTitle("${label}时间 · 日期和时刻都能改")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                val ts = Calendar.getInstance().apply {
                    set(
                        datePicker.year, datePicker.month, datePicker.dayOfMonth,
                        timePicker.hour, timePicker.minute, 0,
                    )
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                applyEdit(trip) { e ->
                    if (isStart) {
                        // 原来就有到达时间的，跟着平移，别让到达跑到发车前面
                        val oldDep = if (e.departAt > 0) e.departAt else trip.departAt
                        val span = if (trip.arriveAt > 0 && oldDep > 0) trip.arriveAt - oldDep else 0L
                        e.copy(departAt = ts, arriveAt = if (span > 0) ts + span else e.arriveAt)
                    } else {
                        e.copy(arriveAt = ts)
                    }
                }
                Toast.makeText(this, "已手动校正${label}时间", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("恢复自动") { _, _ ->
                applyEdit(trip) { if (isStart) it.copy(departAt = 0L) else it.copy(arriveAt = 0L) }
                Toast.makeText(this, "已恢复自动识别", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 文本字段（演出名称 / 座位 / 影厅）：留空并保存 = 恢复自动 */
    private fun editText(trip: Trip, field: String, label: String, current: String) {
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
                applyEdit(trip) {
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

    /** 剩余时长：一天以上按「X 天 Y 小时」，否则「X 小时 Y 分」/「X 分钟」 */
    private fun humanLeft(ms: Long): String {
        val mins = (ms / 60_000L).coerceAtLeast(1).toInt()
        val days = mins / (24 * 60)
        return when {
            days >= 1 -> {
                val restHours = (mins % (24 * 60)) / 60
                if (restHours == 0) "$days 天" else "$days 天 $restHours 小时"
            }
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
            statusLine(this, a11yOk, "无障碍读屏",
                when {
                    !a11yOk -> "未开启"
                    ScreenReaderService.connected -> "已开启"
                    else -> "已开启 · 未连接（可能被系统冻结）"
                })
            statusLine(this, notifOk, "通知监听",
                when {
                    !notifOk -> "未开启"
                    TripNotificationListener.connected -> "已开启"
                    else -> "已开启 · 未连接（可能被系统冻结）"
                })
            statusLine(this, onKinds.isNotEmpty(), "提醒场景", onKinds.joinToString(" / ").ifBlank { "全部关闭" })
            val navOn = NavSwitch.isEnabled(this@MainActivity)
            statusLine(this, navOn, "导航实况", if (navOn) "已开启（高德）" else "未开启")
            val extraOn = ExtraSwitch.enabledList(this@MainActivity)
            statusLine(
                this, extraOn.isNotEmpty(), "扩展实况",
                extraOn.joinToString(" / ") { it.label }.ifBlank { "全部关闭" },
            )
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
        val locOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        locationButton.text = if (locOk) "天气定位　已授权" else "授权定位 · 天气插件显示当地天气"

        buildHeroCarousel()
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
            showTripHint("未识别到行程。\n用智行 / 12306 / 航旅纵横把行程「添加到日历」，或等 12306 出票短信即可自动生成。")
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
        private const val REQ_LOCATION = 1002
        /** 历史出行一次展开多少条；再多就只提示剩余条数，避免一屏滚不完 */
        private const val HISTORY_PAGE = 20
        /** 关于页的开源地址 */
        private const val GITEE_URL = "https://gitee.com/cjmNO1/train-live"

        // 取件码实况卡点击「查看全部」时带这个 extra，打开 App 直接跳到行程页取件记录区
        const val EXTRA_OPEN_PICKUPS = "open_pickups"
        /** 归档后由 CodeLiveManager 发广播，通知前台的行程页刷新记录区 */
        const val ACTION_REFRESH_PICKUPS = "com.xiaoyu.trainlive.REFRESH_PICKUPS"
    }
}
