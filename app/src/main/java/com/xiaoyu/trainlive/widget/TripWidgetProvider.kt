package com.xiaoyu.trainlive.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.xiaoyu.trainlive.MainActivity
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.notification.LiveCard

/**
 * 负一屏 / 桌面小组件。
 *
 * 只做一件事：把 [TripMonitorService] 已经算好的 [LiveCard] 画出来。
 *
 * 为什么不让小组件自己算状态：
 * 状态机（检票 / 晚点 / 即将到站 / 到站收尾）现在只有一份，在服务里。
 * 小组件如果自己再推断一遍，必然出现「通知栏说即将到站、负一屏说已发车」
 * 这种打脸。所以小组件是纯渲染层：服务刷新卡片时顺手把快照存进
 * SharedPreferences，小组件只按快照去 fill 布局。
 *
 * 版式（v1.13）：登机牌式三段 —— 票头（车次 + 状态）、站名行（出发 —— 虚线 —— 到达）、
 * 字段行（座位 / 检票口 / 剩余）。**底色固定品牌蓝，状态只由文字表达**：
 * 卡片摆在桌面上，颜色一变整块壁纸的观感都被牵动，而状态本身已经有文字。
 * 真正按状态换色的只剩通知栏胶囊和通知卡片两处。
 */
class TripWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        appWidgetIds.forEach { id ->
            render(context, appWidgetManager, id)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        render(context, appWidgetManager, appWidgetId)
    }

    /** 首次添加：立刻画一次，避免出现空白卡片 */
    override fun onEnabled(context: Context) {
        refreshAll(context)
    }

    /** 小组件要画的内容：已经从 [LiveCard] 拍平成 RemoteViews 能吃的字段 */
    data class Snap(
        val no: String,
        val status: String,
        val from: String,
        val to: String,
        val dep: String,
        val arr: String,
        val seat: String,
        val gateLabel: String,
        val gate: String,
        val remain: String,
        /** 票面日期，如 12-13；只有「还没发车」时那一格才用它 */
        val date: String,
        val progress: Int,
        val flight: Boolean,
        /** false 时画空态：没有进行中的行程 */
        val hasTrip: Boolean,
    )

    companion object {
        private const val PREFS = "widget_card"
        private const val K_NO = "no"
        private const val K_ROUTE = "route"
        private const val K_FROM = "from"
        private const val K_TO = "to"
        private const val K_SEAT = "seat"
        private const val K_GATE = "gate"
        private const val K_GATE_LABEL = "gateLabel"
        private const val K_STATUS = "statusShort"
        private const val K_COLOR = "color"
        private const val K_DEP = "dep"
        private const val K_ARR = "arr"
        private const val K_PROGRESS = "progress"
        private const val K_TRAILING = "trailing"
        private const val K_FLIGHT = "flight"
        private const val K_AT = "savedAt"

        /** 快照有效期：超过这个时间没有服务刷新，就当没有行程 */
        private const val SNAPSHOT_TTL_MS = 30 * 60_000L

        /** 宽度小于这个 dp 用方形布局 */
        private const val SMALL_WIDTH_DP = 190

        /** 服务每次刷新实况时调用：存快照 + 重画所有实例 */
        fun push(context: Context, card: LiveCard) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(K_NO, card.trainNo)
                .putString(K_ROUTE, card.route)
                .putString(K_FROM, card.fromStation)
                .putString(K_TO, card.toStation)
                .putString(K_SEAT, card.seat)
                .putString(K_GATE, card.gate)
                .putString(K_GATE_LABEL, card.gateLabel)
                .putString(K_STATUS, card.statusShort)
                .putString(K_COLOR, card.statusColor)
                .putString(K_DEP, card.timeText)
                .putString(K_ARR, card.arriveTimeText)
                .putInt(K_PROGRESS, card.progress)
                .putString(K_TRAILING, card.trailing)
                .putBoolean(K_FLIGHT, card.isFlight)
                .putLong(K_AT, System.currentTimeMillis())
                .apply()
            refreshAll(context)
        }

        /** 行程结束：清掉快照，回到空态（负一屏上不该留着已经到站的票） */
        fun clear(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_AT, 0L)
                .apply()
            refreshAll(context)
        }

        /**
         * 重画所有行程卡实例。
         *
         * 公开给 Application 冷启动调用：App 一更新，资源 id 会整体重排，而桌面进程
         * 仍缓存着旧版的 widget 视图层级 —— 表现就是「票头在、下半截空白」。
         * 时钟天气那几款在冷启动已经重画过，行程卡以前要等服务下一拍刷新才恢复，
         * 这中间桌面一直显示旧视图。开机即重画一次即可消除这个错位。
         */
        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(
                ComponentName(context, TripWidgetProvider::class.java),
            )
            ids.forEach { render(context, mgr, it) }
        }

        private fun render(context: Context, mgr: AppWidgetManager, id: Int) {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val savedAt = sp.getLong(K_AT, 0L)
            val fresh = savedAt > 0 && System.currentTimeMillis() - savedAt < SNAPSHOT_TTL_MS
            val width = mgr.getAppWidgetOptions(id)
                .getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)

            // 点卡片进 App（负一屏卡片的标配交互）
            val pi = PendingIntent.getActivity(
                context,
                id,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val snap = if (fresh) snapshotFrom(context, sp) else idleSnap()
            mgr.updateAppWidget(id, buildViews(context, snap, width, pi))
        }

        private fun snapshotFrom(context: Context, sp: android.content.SharedPreferences): Snap {
            val flight = sp.getBoolean(K_FLIGHT, false)
            val gateLabel = sp.getString(K_GATE_LABEL, "检票口").orEmpty()
            val trailing = sp.getString(K_TRAILING, "").orEmpty()
            // trailing 在「还没上车」时给的是检票口，那一格已经单独有了，
            // 再塞进「剩余」会写成「剩余 检票口 3」这种废话。
            val remain = if (trailing.contains(gateLabel)) "" else trailing

            val route = sp.getString(K_ROUTE, "").orEmpty()
            val parts = route.split("→", "->").map { it.trim() }
            val from = sp.getString(K_FROM, "").orEmpty()
                .ifBlank { parts.getOrNull(0).orEmpty() }
            val to = sp.getString(K_TO, "").orEmpty()
                .ifBlank { parts.getOrNull(1).orEmpty() }

            return Snap(
                no = sp.getString(K_NO, "").orEmpty(),
                status = sp.getString(K_STATUS, "").orEmpty(),
                from = from.ifBlank { "—" },
                to = to,
                dep = sp.getString(K_DEP, "").orEmpty(),
                arr = sp.getString(K_ARR, "").orEmpty(),
                seat = prettySeat(sp.getString(K_SEAT, "").orEmpty()),
                gateLabel = gateLabel,
                gate = sp.getString(K_GATE, "").orEmpty(),
                remain = remain,
                date = today(),
                progress = sp.getInt(K_PROGRESS, 0).coerceIn(0, 100),
                flight = flight,
                hasTrip = true,
            )
        }

        private fun idleSnap() = Snap(
            no = "TrainLive",
            status = "",
            from = "暂无行程",
            to = "",
            dep = "",
            arr = "",
            seat = "—",
            gateLabel = "检票口",
            gate = "—",
            remain = "",
            date = today(),
            progress = 0,
            flight = false,
            hasTrip = false,
        )

        /** 现场卡只在行程当天存在，所以「今天」就是票面日期 */
        private fun today(): String =
            java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                .format(java.util.Date())

        /** `03车06B号` → `03 车 06B`：票面上车厢和座位是两段信息，挤在一起读不动 */
        internal fun prettySeat(raw: String): String {
            val s = raw.trim().removeSuffix("号")
            if (s.isBlank()) return "—"
            val m = Regex("^(\\d+)\\s*车\\s*(.+)$").find(s) ?: return s
            return "${m.groupValues[1]} 车 ${m.groupValues[2].trim()}"
        }

        /**
         * 把快照画成 RemoteViews。
         *
         * 抽成公开方法是为了能在 debug 变体里 `apply()` 到一块 Bitmap 上做像素级验收
         * —— 桌面小组件由桌面进程渲染，adb 截不到它，只能自己画一遍。
         */
        fun buildViews(
            context: Context,
            snap: Snap,
            widthDp: Int,
            click: PendingIntent? = null,
        ): RemoteViews {
            val small = widthDp in 1 until SMALL_WIDTH_DP
            val v = RemoteViews(
                context.packageName,
                if (small) R.layout.widget_trip_small else R.layout.widget_trip,
            )
            click?.let { v.setOnClickPendingIntent(R.id.widget_root, it) }

            v.setTextViewText(R.id.widget_no, snap.no)
            // 轨道蓝/红两条叠在一个框里，按票种显隐（RemoteViews 换不了 progressDrawable）
            v.setProgressBar(R.id.widget_track, 100, snap.progress, false)
            v.setProgressBar(R.id.widget_track_flight, 100, snap.progress, false)
            v.setViewVisibility(
                R.id.widget_track,
                if (snap.flight) View.GONE else View.VISIBLE,
            )
            v.setViewVisibility(
                R.id.widget_track_flight,
                if (snap.flight) View.VISIBLE else View.GONE,
            )
            v.setImageViewResource(
                R.id.widget_arrow_icon,
                if (snap.flight) R.drawable.ic_flight_card else R.drawable.ic_train_card,
            )
            // 火车蓝票头、飞机红票头：两种票一眼分得开，而不是同一张纸换个字
            v.setInt(
                R.id.widget_head,
                "setBackgroundResource",
                if (snap.flight) R.drawable.widget_head_flight else R.drawable.widget_head,
            )

            if (!snap.hasTrip) {
                // 空态不是「把字清空」，那样会剩下一张印着破折号的空票。
                // 直接收起站名行、时间轴、字段行，只在票头留一句说明。
                v.setTextViewText(R.id.widget_from, "暂无进行中的行程")
                v.setTextViewTextSize(
                    R.id.widget_from,
                    TypedValue.COMPLEX_UNIT_SP,
                    if (small) 14f else 17f,
                )
                v.setViewVisibility(R.id.widget_to, View.GONE)
                v.setViewVisibility(R.id.widget_station_row, View.VISIBLE)
                v.setViewVisibility(R.id.widget_time_row, View.GONE)
                v.setViewVisibility(R.id.widget_cells_row, View.GONE)
                v.setViewVisibility(R.id.widget_status, View.GONE)
                if (!small) {
                    v.setViewVisibility(R.id.widget_route_line, View.GONE)
                    v.setViewVisibility(R.id.widget_from_label, View.GONE)
                    v.setViewVisibility(R.id.widget_to_label, View.GONE)
                    v.setViewVisibility(R.id.widget_hint, View.VISIBLE)
                }
                return v
            }

            v.setTextViewText(R.id.widget_from, snap.from)
            v.setTextViewText(R.id.widget_to, snap.to)
            v.setTextViewText(R.id.widget_dep, snap.dep)
            v.setTextViewText(R.id.widget_arr, snap.arr)
            v.setTextViewText(R.id.widget_seat, snap.seat)
            // 飞机上没有「车厢」，宽版那格标签得跟着改，不然票面在说谎
            if (!small) {
                v.setTextViewText(
                    R.id.widget_seat_label,
                    if (snap.flight) "座位" else "车厢 · 座位",
                )
            }

            if (snap.status.isBlank()) {
                v.setViewVisibility(R.id.widget_status, View.GONE)
            } else {
                v.setViewVisibility(R.id.widget_status, View.VISIBLE)
                v.setTextViewText(R.id.widget_status, snap.status)
            }

            // 还没发车时 trailing 给的是检票口（已在第二格），第三格空着难看，
            // 而顶上已经写着状态，再重复一遍「待发车」纯属占位 —— 改放票面日期。
            // 到站后 trailing 变成「21:34 到站」，配「剩余」这顶帽子不通顺，
            // 改成「到达 21:34」：同一格信息，读起来是一句人话。
            val arrived = snap.remain.endsWith("到站") || snap.remain.endsWith("落地")
            val remainLabel = when {
                arrived -> "到达"
                snap.remain.isBlank() -> "日期"
                else -> "剩余"
            }
            val remainValue = when {
                arrived -> snap.remain.substringBeforeLast(' ')
                snap.remain.isBlank() -> snap.date
                else -> snap.remain
            }
            v.setTextViewText(R.id.widget_remain_label, remainLabel)
            v.setTextViewText(R.id.widget_remain, remainValue)
            // 剩下一整块强调色：火车用品牌蓝、航班用航司红，跟票头同一套色
            v.setTextColor(
                R.id.widget_remain,
                Color.parseColor(if (snap.flight) "#FFB33A33" else "#FF2E7BF6"),
            )

            // 检票口 / 登机口 这两格只有宽版有；方形版靠「剩余」一格顶住
            if (!small) {
                v.setTextViewText(R.id.widget_gate_label, snap.gateLabel)
                v.setTextViewText(R.id.widget_gate, snap.gate.ifBlank { "—" })
                v.setViewVisibility(R.id.widget_hint, View.GONE)
            }
            return v
        }
    }
}
