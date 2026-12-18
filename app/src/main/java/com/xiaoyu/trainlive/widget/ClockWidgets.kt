package com.xiaoyu.trainlive.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.xiaoyu.trainlive.MainActivity
import com.xiaoyu.trainlive.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 两个 4×2 时钟插件（时钟天气 / 农历时钟）。图标为原创矢量绘制，无第三方素材。
 *
 * 设计要点：
 * - 时间 / 日期 / 星期 / 农历全部按系统当前时间实时计算，按分钟刷新；
 * - AppWidget 的 updatePeriodMillis 最短 30 分钟，达不到「分钟级跳字」，
 *   所以用 AlarmManager 在每分钟整点发一次 [ACTION_TICK]，收到后重画全部实例；
 * - 天气走 [WeatherRepo]：真实定位 → Open-Meteo → 缓存到 SharedPreferences，
 *   插件只读缓存不联网；刷新由 App 启动 / 权限授权 / 分钟 TICK（30 分钟节流）触发。
 *
 * 农历用 Android 自带的 ICU [android.icu.util.ChineseCalendar]，不引第三方库。
 */
object ClockWidgets {

    const val ACTION_TICK = "com.xiaoyu.trainlive.CLOCK_TICK"
    const val ACTION_SWITCH_QUOTE_THEME = "com.xiaoyu.trainlive.QUOTE_SWITCH_THEME"
    private const val TAG = "ClockWidgets"
    private const val PREFS = "clock_widget"

    // ---- 天气缓存键（真实数据由 WeatherRepo 写入，见 WeatherRepo.kt） ----
    private const val K_CITY = "city"
    private const val K_COND = "cond"
    private const val K_TEMP = "temp"
    private const val K_FEEL = "feel"
    private const val K_HUMID = "humid"
    private const val K_WIND = "wind"
    private const val K_AQI = "aqi"

    data class Weather(
        val city: String,
        val cond: String,
        val temp: String,
        val feel: String,
        val humid: String,
        val wind: String,
        val aqi: String,
    )

    private fun weatherSnapshot(context: Context): Weather = WeatherRepo.cached(context)

    /** 供以后接天气 API / 设置页写入 */
    fun saveWeather(
        context: Context,
        city: String, cond: String, temp: String,
        feel: String, humid: String, wind: String, aqi: String,
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_CITY, city).putString(K_COND, cond).putString(K_TEMP, temp)
            .putString(K_FEEL, feel).putString(K_HUMID, humid)
            .putString(K_WIND, wind).putString(K_AQI, aqi).apply()
        refreshAll(context)
    }

    // ---- 时间 / 农历 ----
    data class TimeSnap(
        val hms: String,
        val hm: String,
        val date: String,
        val ampm: String,
        val lunar: String,
        val lunarShort: String,
        val weekDays: List<Pair<String, String>>, // (日, 周x) 7 个，今天在 index 3
    )

    private val weekNames = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
    private val stems = "甲乙丙丁戊己庚辛壬癸"
    private val branches = "子丑寅卯辰巳午未申酉戌亥"
    private val zodiacs = "鼠牛虎兔龙蛇马羊猴鸡狗猪"
    private val lunarMonths = arrayOf("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")

    private fun floorMod(value: Int, mod: Int): Int = ((value % mod) + mod) % mod

    private fun lunarDayName(day: Int): String = when {
        day == 10 -> "初十"
        day < 10 -> "初" + "一二三四五六七八九"[day - 1]
        day == 20 -> "二十"
        day < 20 -> "十" + "一二三四五六七八九"[day - 11]
        day == 30 -> "三十"
        else -> "廿" + "一二三四五六七八九"[day - 21]
    }

    fun timeSnap(now: Date = Date()): TimeSnap {
        val cal = Calendar.getInstance(Locale.CHINA).apply { time = now }
        val hms = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(now)
        val hm = SimpleDateFormat("HH:mm", Locale.CHINA).format(now)
        val ampm = if (cal.get(Calendar.AM_PM) == Calendar.AM) "上午" else "下午"
        val date = "${cal.get(Calendar.MONTH) + 1}月${cal.get(Calendar.DAY_OF_MONTH)}日 ${weekNames[cal.get(Calendar.DAY_OF_WEEK) - 1]} $ampm"

        // 一周日期条：以今天为中心，前 3 后 3
        val weekDays = (0..6).map { i ->
            val d = Calendar.getInstance(Locale.CHINA).apply {
                time = now
                add(Calendar.DAY_OF_MONTH, i - 3)
            }
            "${d.get(Calendar.DAY_OF_MONTH)}" to weekNames[d.get(Calendar.DAY_OF_WEEK) - 1]
        }

        var lunarShort = ""
        var lunar = ""
        try {
            val cc = android.icu.util.ChineseCalendar(Locale.CHINA).apply { time = now }
            // 农历月/日直接取 ICU；干支年不能用 EXTENDED_YEAR（它是 60 甲子循环里的
            // 「扩展年号」，真机上 2026-12 会算成 2023 癸卯）。改由公历年推导，
            // 只在「公历 1/2 月且农历仍是冬月/腊月」时回退一年（还没过春节）。
            val m = cc.get(android.icu.util.ChineseCalendar.MONTH) // 0-based
            val d = cc.get(android.icu.util.ChineseCalendar.DAY_OF_MONTH)
            val leap = cc.get(android.icu.util.ChineseCalendar.IS_LEAP_MONTH) == 1
            val gCal = Calendar.getInstance(Locale.CHINA).apply { time = now }
            val stillPrevLunarYear = gCal.get(Calendar.MONTH) <= 1 && m >= 10 // 1/2月 + 冬月(10)/腊月(11)
            val y = if (stillPrevLunarYear) gCal.get(Calendar.YEAR) - 1 else gCal.get(Calendar.YEAR)
            val stem = stems[floorMod(y - 4, 10)]
            val branch = branches[floorMod(y - 4, 12)]
            val animal = zodiacs[floorMod(y - 4, 12)]
            val monthText = (if (leap) "闰" else "") + lunarMonths[m] + "月" + lunarDayName(d)
            lunar = "$stem${branch}($animal)年 $monthText"
            lunarShort = "$stem${branch}年$monthText"
        } catch (e: Throwable) {
            // 极老机型没有 ICU 农历时降级：只显示公历，不崩
            lunar = date
            lunarShort = date
            Log.w(TAG, "农历计算失败: ${e.message}")
        }
        return TimeSnap(hms, hm, date, ampm, lunar, lunarShort, weekDays)
    }

    // ---- 点击跳转 ----
    private fun appIntent(context: Context, id: Int, pkg: String): PendingIntent {
        // 先落到本 App 的透明中转页，由它（前台）再拉起目标 App。
        // 直接从 AppWidget 拉第三方会被 Flyme 判定为「后台关联启动」，每次弹「是否打开 XX」；
        // 经中转后属前台正常启动，不再询问。目标不存在则中转页回落 MainActivity。
        val intent = Intent(context, WidgetLaunchActivity::class.java)
            .putExtra(WidgetLaunchActivity.EXTRA_PACKAGE, pkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun clickApp(context: Context, id: Int): PendingIntent = appIntent(context, id, context.packageName)
    private fun clickClock(context: Context, id: Int): PendingIntent = appIntent(context, id, "com.android.alarmclock")
    private fun clickCalendar(context: Context, id: Int): PendingIntent = appIntent(context, id, "com.android.calendar")
    private fun clickWeather(context: Context, id: Int): PendingIntent = appIntent(context, id, "com.meizu.flyme.weather")

    // ---- 刷新全部实例 ----
    fun refreshAll(context: Context) {
        try {
            val mgr = AppWidgetManager.getInstance(context)
            renderWeather(context, mgr, mgr.getAppWidgetIds(ComponentName(context, ClockWeatherWidgetProvider::class.java)))
            renderLunar(context, mgr, mgr.getAppWidgetIds(ComponentName(context, LunarClockWidgetProvider::class.java)))
            renderDailyQuote(context, mgr, mgr.getAppWidgetIds(ComponentName(context, DailyQuoteWidgetProvider::class.java)))
        } catch (e: Throwable) {
            Log.w(TAG, "刷新失败: ${e.message}")
        }
    }

    fun renderWeather(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        val t = timeSnap()
        val w = weatherSnapshot(context)
        ids.forEach { id ->
            val v = RemoteViews(context.packageName, R.layout.widget_clock_weather)

            // 三个点击区：时钟→时钟App，日期/农历→日历App，天气详情→天气App
            v.setOnClickPendingIntent(R.id.cw_time, clickClock(context, 6000 + id))
            v.setOnClickPendingIntent(R.id.cw_date, clickCalendar(context, 6100 + id))
            v.setOnClickPendingIntent(R.id.cw_lunar, clickCalendar(context, 6200 + id))
            v.setOnClickPendingIntent(R.id.cw_feel, clickWeather(context, 6300 + id))
            v.setOnClickPendingIntent(R.id.cw_wind, clickWeather(context, 6400 + id))
            v.setOnClickPendingIntent(R.id.cw_loc, clickWeather(context, 6500 + id))

            // 用 HH:mm：AppWidget 只能每分钟可靠刷新，带秒会「冻结」一分钟反而像坏钟
            v.setTextViewText(R.id.cw_time, t.hm)
            v.setTextViewText(R.id.cw_date, t.date)
            v.setTextViewText(R.id.cw_lunar, t.lunar)

            // 7 列日期（今日 index 3 在布局里已固定高亮，只填字）
            val numIds = intArrayOf(R.id.cw_day_n_0, R.id.cw_day_n_1, R.id.cw_day_n_2, R.id.cw_day_n_3, R.id.cw_day_n_4, R.id.cw_day_n_5, R.id.cw_day_n_6)
            val wkIds = intArrayOf(R.id.cw_day_w_0, R.id.cw_day_w_1, R.id.cw_day_w_2, R.id.cw_day_w_3, R.id.cw_day_w_4, R.id.cw_day_w_5, R.id.cw_day_w_6)
            t.weekDays.forEachIndexed { i, (day, wk) ->
                v.setTextViewText(numIds[i], day)
                v.setTextViewText(wkIds[i], wk)
            }

            // 天气详情（叠在前 3 列下方空白区）：两行排布，避免三个字段挤一行溢出到今日列
            // 第一行：气温 + 湿度；第二行：风力 + 体感温度
            v.setTextViewText(R.id.cw_feel, "气温:${w.temp}  湿度:${w.humid}")
            v.setTextViewText(R.id.cw_wind, "${w.wind}  体感:${w.feel}")
            v.setTextViewText(R.id.cw_loc, "⚲  ${w.city} ${w.cond}")

            // 后 4 列逐日天气：真实 Open-Meteo 预报（今天 + 未来 3 天）
            val fcIcon = intArrayOf(R.id.cw_fc_i_0, R.id.cw_fc_i_1, R.id.cw_fc_i_2, R.id.cw_fc_i_3)
            val fcCond = intArrayOf(R.id.cw_cond_0, R.id.cw_cond_1, R.id.cw_cond_2, R.id.cw_cond_3)
            val fcTemp = intArrayOf(R.id.cw_fc_t_0, R.id.cw_fc_t_1, R.id.cw_fc_t_2, R.id.cw_fc_t_3)
            val drawables = intArrayOf(R.drawable.wx_sunny, R.drawable.wx_cloudy, R.drawable.wx_rain, R.drawable.wx_overcast)
            val forecast = WeatherRepo.forecast(context) // List<(文案, 温度, 图标档位 0晴1云2雨3雪)>
            for (i in 0..3) {
                val f = forecast.getOrNull(i)
                if (i == 0) {
                    // 今日格用 current 此刻天气，和地点行口径一致。
                    // 不能用 daily[0]：它是「全天代表」天气，Open-Meteo 会把凌晨那场雾
                    // 算成全天代表，导致白天顶部仍显示「雾」（例：current=阴、daily[0]=雾）。
                    v.setTextViewText(fcCond[0], w.cond)
                    v.setImageViewResource(fcIcon[0], iconFor(w.cond))
                } else {
                    v.setTextViewText(fcCond[i], f?.first ?: "—")
                    v.setImageViewResource(fcIcon[i], drawables.getOrNull(f?.third ?: 1) ?: R.drawable.wx_cloudy)
                }
                v.setTextViewText(fcTemp[i], f?.second ?: "—")
                // 天气列点进去也是天气 App
                v.setOnClickPendingIntent(fcIcon[i], clickWeather(context, 6600 + i))
                v.setOnClickPendingIntent(fcTemp[i], clickWeather(context, 6700 + i))
            }
            mgr.updateAppWidget(id, v)
        }
    }

    fun renderLunar(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        val t = timeSnap()
        val w = weatherSnapshot(context)
        ids.forEach { id ->
            val v = RemoteViews(context.packageName, R.layout.widget_lunar_clock)
            // 点击区：时钟卡→时钟App，日期→日历App，农历→日历App，天气卡→天气App
            v.setOnClickPendingIntent(R.id.lc_clock_card, clickClock(context, 7000 + id))
            v.setOnClickPendingIntent(R.id.lc_date, clickCalendar(context, 7100 + id))
            v.setOnClickPendingIntent(R.id.lc_lunar_card, clickCalendar(context, 7200 + id))
            v.setOnClickPendingIntent(R.id.lc_weather_card, clickWeather(context, 7300 + id))
            v.setTextViewText(R.id.lc_time, t.hm)
            v.setTextViewText(R.id.lc_date, t.date)
            v.setTextViewText(R.id.lc_lunar, t.lunarShort)
            v.setTextViewText(R.id.lc_temp, w.temp)
            v.setTextViewText(R.id.lc_cond, w.cond)
            v.setTextViewText(R.id.lc_city, w.city)
            v.setImageViewResource(R.id.lc_cactus, R.drawable.wx_balloons)
            mgr.updateAppWidget(id, v)
        }
    }

    /**
     * 「每日一句」插件：五款原创风格全部保留，点按卡片在摆烂人生 / 励志人生 /
     * 每日一句英语 / 极简日常 / 赛博霓虹之间循环切换，只改本地风格、不跳转任何外部 App。
     * 文案走 [DailyQuotes.today]（确定性「每日一换」，跨天自动切换），
     * 无第三方内容、无网络请求。
     */
    fun renderDailyQuote(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        val quote = DailyQuotes.today(context)
        val layouts = intArrayOf(
            R.layout.widget_quote_slack,
            R.layout.widget_quote_moti,
            R.layout.widget_quote_en,
            R.layout.widget_quote_mini,
            R.layout.widget_quote_neon,
        )
        val layout = layouts[DailyQuotes.currentTheme(context)]
        ids.forEach { id ->
            val v = RemoteViews(context.packageName, layout)
            val switchIntent = Intent(ACTION_SWITCH_QUOTE_THEME)
                .setComponent(ComponentName(context, DailyQuoteWidgetProvider::class.java))
            val pi = PendingIntent.getBroadcast(
                context, 6800 + id, switchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            v.setOnClickPendingIntent(R.id.q_root, pi)
            v.setTextViewText(R.id.q_kicker, quote.kicker)
            v.setTextViewText(R.id.q_main, quote.main)
            v.setTextViewText(R.id.q_sub, quote.sub)
            v.setViewVisibility(R.id.q_sub, if (quote.sub.isBlank()) View.GONE else View.VISIBLE)
            v.setTextViewText(R.id.q_meta, quote.meta)
            mgr.updateAppWidget(id, v)
        }
    }

    private fun iconFor(cond: String): Int = when {
        cond.contains("雨") -> R.drawable.wx_rain
        cond.contains("阴") -> R.drawable.wx_overcast
        cond.contains("云") -> R.drawable.wx_cloudy
        else -> R.drawable.wx_sunny
    }

    // ---- 分钟级闹钟 ----
    /** 在下一个整分对齐点发一次 TICK，接到后重画并再排下一次 */
    fun scheduleNextTick(context: Context) {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            add(Calendar.MINUTE, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val pi = PendingIntent.getBroadcast(
            context, 9001, Intent(ACTION_TICK).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC, next.timeInMillis, pi)
            } else {
                am.setExact(AlarmManager.RTC, next.timeInMillis, pi)
            }
        } catch (e: Throwable) {
            // 没有精确闹钟权限时退回不精确，至少分钟附近会刷
            am.set(AlarmManager.RTC, next.timeInMillis, pi)
            Log.w(TAG, "精确闹钟不可用，退回普通闹钟: ${e.message}")
        }
        Log.d(TAG, "下一次时钟刷新: ${next.time}（当前 ${now.time}）")
    }
}

/** Provider A：时钟天气（图2） */
class ClockWeatherWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        ClockWidgets.renderWeather(context, mgr, ids)
        ClockWidgets.scheduleNextTick(context)
    }

    override fun onEnabled(context: Context) {
        ClockWidgets.refreshAll(context)
        ClockWidgets.scheduleNextTick(context)
    }
}

/** Provider B：农历时钟（图3） */
class LunarClockWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        ClockWidgets.renderLunar(context, mgr, ids)
        ClockWidgets.scheduleNextTick(context)
    }

    override fun onEnabled(context: Context) {
        ClockWidgets.refreshAll(context)
        ClockWidgets.scheduleNextTick(context)
    }
}

/** Provider C：每日一句（五款原创风格点按切换，不跳转外部 App） */
class DailyQuoteWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ClockWidgets.ACTION_SWITCH_QUOTE_THEME) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, DailyQuoteWidgetProvider::class.java))
            DailyQuotes.nextTheme(context)
            ClockWidgets.renderDailyQuote(context, mgr, ids)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        ClockWidgets.renderDailyQuote(context, mgr, ids)
        ClockWidgets.scheduleNextTick(context)
    }

    override fun onEnabled(context: Context) {
        ClockWidgets.refreshAll(context)
        ClockWidgets.scheduleNextTick(context)
    }
}

/** 分钟闹钟 / 开机 / 时间变更：统一重画并重排；顺带按 30 分钟节流刷新真实天气 */
class ClockTickReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        ClockWidgets.refreshAll(app)
        ClockWidgets.scheduleNextTick(app)
        // 只在整分 TICK 时拉天气（开机/时间变更不额外联网）；TTL 30 分钟，过期才拉，
        // goAsync 保住 receiver 生命周期，等网络线程回调后再 finish，避免被系统提前冻结。
        if (intent.action == ClockWidgets.ACTION_TICK && WeatherRepo.isStale(app)) {
            val pending = goAsync()
            WeatherRepo.refresh(app) { _ ->
                ClockWidgets.refreshAll(app)
                pending.finish()
            }
        }
    }
}
