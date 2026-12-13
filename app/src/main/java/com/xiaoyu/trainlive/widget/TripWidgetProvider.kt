package com.xiaoyu.trainlive.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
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
 * SharedPreferences 并广播刷新，小组件只负责按快照选一个布局去 fill。
 *
 * 服务不在跑时（行程窗口外），用最后一次快照显示；快照过期就显示空态。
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
        renderAll(context)
    }

    companion object {
        private const val PREFS = "widget_card"
        private const val K_NO = "no"
        private const val K_ROUTE = "route"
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
            renderAll(context)
        }

        /** 行程结束：清掉快照，回到空态（负一屏上不该留着已经到站的票） */
        fun clear(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_AT, 0L)
                .apply()
            renderAll(context)
        }

        private fun renderAll(context: Context) {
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
            val small = width in 1 until SMALL_WIDTH_DP

            val layout = if (small) R.layout.widget_trip_small else R.layout.widget_trip
            val v = RemoteViews(context.packageName, layout)

            // 点卡片进 App（负一屏卡片的标配交互）
            val pi = PendingIntent.getActivity(
                context,
                id,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            v.setOnClickPendingIntent(R.id.widget_root, pi)

            if (!fresh) {
                renderIdle(context, v, small)
                mgr.updateAppWidget(id, v)
                return
            }

            val no = sp.getString(K_NO, "").orEmpty()
            val color = runCatching { Color.parseColor(sp.getString(K_COLOR, "#6B7280")) }
                .getOrDefault(Color.parseColor("#6B7280"))

            v.setTextViewText(R.id.widget_no, no.ifBlank { "行程实况" })
            v.setTextViewText(R.id.widget_status, sp.getString(K_STATUS, "").orEmpty())
            v.setTextColor(R.id.widget_status, color)
            // 图标块按状态色画成渐变圆角方块（RemoteViews 不能给 ImageView 加背景色），
            // 与通知卡片的图标块保持同一套视觉；纯白图标直接压在壁纸上看不清。
            val flight = sp.getBoolean(K_FLIGHT, false)
            v.setImageViewBitmap(
                R.id.widget_icon,
                renderIconTile(
                    if (flight) R.drawable.ic_flight_card else R.drawable.ic_train_card,
                    color,
                    context,
                ),
            )

            val route = sp.getString(K_ROUTE, "").orEmpty()
            v.setTextViewText(R.id.widget_route, route.ifBlank { "—" })

            v.setTextViewText(R.id.widget_dep, sp.getString(K_DEP, "").orEmpty())
            v.setTextViewText(R.id.widget_arr, sp.getString(K_ARR, "").orEmpty())

            val progress = sp.getInt(K_PROGRESS, 0).coerceIn(0, 100)
            v.setProgressBar(R.id.widget_track, 100, progress, false)
            // 轨道颜色跟状态走。RemoteViews 没有直接的 tint 接口，
            // 只能走 API 31 起的反射式 setColorStateList；老系统保持中性色。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    v.setColorStateList(
                        R.id.widget_track,
                        "setProgressTintList",
                        android.content.res.ColorStateList.valueOf(color),
                    )
                }
            }

            val seat = sp.getString(K_SEAT, "").orEmpty()
            val gate = sp.getString(K_GATE, "").orEmpty()
            val gateLabel = sp.getString(K_GATE_LABEL, "检票口").orEmpty()
            val trailing = sp.getString(K_TRAILING, "").orEmpty()
            val gateText = if (gate.isNotBlank()) "$gateLabel $gate" else ""
            // 检票口只在「还没上车」时有用，而那一刻它本身就在 trailing 里
            // （trailing 的规则是：未发车给检票口，上车后给剩余时长）。
            // 所以元信息这一格不再重复写检票口：真机上曾出现
            // 「03车06B号 · 检票口 3 …… 检票口 3」，以及上车后还挂着无用的检票口。
            val meta = seat.ifBlank { gateText }.ifBlank { route }

            v.setTextViewText(R.id.widget_meta, meta)
            if (small) {
                // 小尺寸里 meta 与 trailing 共用一行：有剩余时长就优先它
                if (trailing.isNotBlank()) v.setTextViewText(R.id.widget_meta, trailing)
            } else {
                v.setTextViewText(R.id.widget_trailing, trailing)
            }

            mgr.updateAppWidget(id, v)
        }

        /**
         * 场景图标块：状态色渐变圆角方块 + 白色图标。
         *
         * 为什么是位图：RemoteViews 不能给 ImageView 设置带圆角的背景色，
         * `setInt(..., "setBackgroundColor", c)` 会变成直角色块，很难看。
         * 画成位图就能同时拿到渐变 + 圆角，和通知卡片的图标块完全一致。
         */
        private fun renderIconTile(iconRes: Int, color: Int, context: Context) = run {
            val dm = context.resources.displayMetrics
            val d = dm.density
            val size = (24 * d).toInt()
            val bmp = android.graphics.Bitmap.createBitmap(
                size, size, android.graphics.Bitmap.Config.ARGB_8888,
            )
            bmp.setDensity(dm.densityDpi)
            val c = android.graphics.Canvas(bmp)
            val body = android.graphics.Path().apply {
                addRoundRect(
                    android.graphics.RectF(0f, 0f, size.toFloat(), size.toFloat()),
                    8 * d, 8 * d, android.graphics.Path.Direction.CW,
                )
            }
            c.save()
            c.clipPath(body)
            c.drawRect(
                0f, 0f, size.toFloat(), size.toFloat(),
                android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    shader = android.graphics.LinearGradient(
                        0f, 0f, size.toFloat(), size.toFloat(),
                        androidx.core.graphics.ColorUtils.blendARGB(color, android.graphics.Color.WHITE, 0.18f),
                        androidx.core.graphics.ColorUtils.blendARGB(color, android.graphics.Color.BLACK, 0.10f),
                        android.graphics.Shader.TileMode.CLAMP,
                    )
                },
            )
            c.restore()

            val drawable = androidx.core.content.ContextCompat.getDrawable(context, iconRes)
            if (drawable != null) {
                val inner = (15 * d).toInt()
                val off = (size - inner) / 2
                drawable.setTint(android.graphics.Color.WHITE)
                drawable.setBounds(off, off, off + inner, off + inner)
                drawable.draw(c)
            }
            bmp
        }

        private fun renderIdle(context: Context, v: RemoteViews, small: Boolean) {            val prefs = TripPrefsRef
            v.setTextViewText(
                R.id.widget_no,
                context.getString(R.string.app_name),
            )
            v.setTextViewText(R.id.widget_status, prefs.idleStatus)
            v.setTextColor(R.id.widget_status, Color.parseColor("#8C929B"))
            v.setImageViewResource(R.id.widget_icon, R.drawable.ic_train_card)
            v.setTextViewText(R.id.widget_route, prefs.idleTitle)
            v.setTextViewText(R.id.widget_dep, "")
            v.setTextViewText(R.id.widget_arr, "")
            v.setProgressBar(R.id.widget_track, 100, 0, false)
            v.setTextViewText(R.id.widget_meta, prefs.idleHint)
            if (!small) v.setTextViewText(R.id.widget_trailing, "")
            else v.setTextViewText(R.id.widget_meta, prefs.idleHint)
            v.setViewVisibility(R.id.widget_arr, if (small) View.GONE else View.VISIBLE)
        }

        /** 空态文案集中放一处，避免布局里再写死一遍 */
        private object TripPrefsRef {
            const val idleStatus = "空闲"
            const val idleTitle = "暂无进行中的行程"
            const val idleHint = "在 App 里授权日历后自动显示"
        }
    }
}
