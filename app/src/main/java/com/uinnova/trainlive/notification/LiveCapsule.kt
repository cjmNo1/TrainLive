package com.uinnova.trainlive.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import com.uinnova.trainlive.R
import kotlin.math.ceil

/**
 * 行程实况胶囊 —— 核心渲染类。
 *
 * 原理（来自 Flyme 公开能力，PinMe / starSchedule 同款）：
 * 给 Notification 塞一组 notification.live.* 的 Bundle extras，
 * 系统识别为「实况通知」，在锁屏底部、状态栏、息屏显示成胶囊/卡片。
 * 同一个 notificationId 反复 notify 即可刷新内容，cancel 即消失。
 *
 * 降级策略：非 Flyme / 实况关闭 → 普通常驻通知，保证任何机型都能看到提醒。
 */
class LiveCapsule(private val context: Context) {

    private val nm = context.getSystemService<NotificationManager>()!!
    private val capsuleColor = "#FF6D00" // 默认橙色胶囊
    /** 上次推送的内容签名；内容未变时跳过 notify，实现「只在关键节点弹」 */
    private var lastSignature: String? = null

    companion object {
        private const val TAG = "LiveCapsule"
        private const val CHANNEL_ID = "trip_live_channel"
        private const val NOTIFICATION_ID = 3001
    }

    init {
        createChannel()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.channel_live_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.channel_live_desc)
                setBypassDnd(true)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    /** 检测 Flyme 实况通知是否可用 */
    fun isFlymeLiveAvailable(): Boolean {
        if (!Build.MANUFACTURER.equals("meizu", ignoreCase = true)) return false
        if (getFlymeVersion() < 11) return false
        if (context.checkSelfPermission("flyme.permission.READ_NOTIFICATION_LIVE_STATE")
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "缺少 flyme.permission.READ_NOTIFICATION_LIVE_STATE")
            return false
        }
        return try {
            val call = context.contentResolver.call(
                "content://com.android.systemui.notification.provider".toUri(),
                "isNotificationLiveEnabled",
                null as String?,
                null as Bundle?,
            )
            call?.getBoolean("result", false) ?: false
        } catch (e: Exception) {
            Log.w(TAG, "检测 Flyme 实况开关失败: ${e.message}")
            false
        }
    }

    private fun getFlymeVersion(): Int {
        val display = Build.DISPLAY ?: return -1
        return Regex("""Flyme\s*([0-9]+)""").find(display)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: -1
    }

    /**
     * 展示 / 刷新实况卡片。
     *
     * 关键节点驱动：只在 [LiveCard.signature] 变化时 notify（弹一次）。
     * 卡片内容里不含逐秒倒计时，因此平时静止常驻，不会周期性打扰。
     *
     * @param arrived 已到达/已取消 → 取消通知
     */
    fun show(card: LiveCard, arrived: Boolean) {
        if (arrived) {
            cancel()
            return
        }
        val signature = card.signature()
        if (signature == lastSignature) return
        lastSignature = signature

        if (isFlymeLiveAvailable()) {
            showFlyme(card)
        } else {
            showFallback(card)
        }
    }

    private fun showFlyme(card: LiveCard) {
        val rgb = Color.parseColor(card.statusColor)

        // 卡片背景透明，由 Flyme 的圆角容器当底（避免「大圈套小圈」）。
        // 容器明暗跟随系统，因此文字色也要跟着切换，否则深色模式会黑字黑底。
        val night = isNightMode()
        val cPrimary = if (night) Color.WHITE else Color.parseColor("#FF16181C")
        val cSecondary = if (night) Color.parseColor("#FFB9BEC6") else Color.parseColor("#FF5A6068")
        val cMeta = if (night) Color.parseColor("#FFE8EAED") else Color.parseColor("#FF33363B")

        // A2 的视觉核心：状态由「实心胶囊」这块形状承载。
        // Flyme 渲染展开卡片时会覆盖单个 TextView 的 setTextColor，
        // 唯有色块/色条这类形状不受影响，所以状态色必须画在背景上。
        // 深色卡片上把状态色提亮一档，否则 #2C6BF2 这类会糊进深灰底。
        val pillColor = if (night) ColorUtils.blendARGB(rgb, Color.WHITE, 0.22f) else rgb
        // 胶囊内文字按底色亮度自动取黑/白，任何状态色都读得清
        val onPill = if (ColorUtils.calculateLuminance(pillColor) > 0.55) {
            Color.parseColor("#FF16181C")
        } else {
            Color.WHITE
        }
        // 标题行左侧图标块：同色系深一档，压得住白图标
        val tileColor = if (night) ColorUtils.blendARGB(rgb, Color.BLACK, 0.28f) else rgb

        // 场景图标：火车 / 飞机
        val iconRes = if (card.isFlight) R.drawable.ic_flight_card else R.drawable.ic_train_card

        // 展开卡片 = 自定义 RemoteViews，通过 notification.live.capsule.content.remote.view
        // 交给 Flyme 渲染。布局见 live_card.xml。
        //
        // 注意：状态胶囊 / 图标色块 / 行程轨道全部是「预先画好的位图」。
        // 原因是 Flyme 渲染展开卡片时会覆盖对单个 TextView 的 setTextColor，
        // 纯文字状态永远只有一个颜色；而位图是像素，系统改不动。
        val big = RemoteViews(context.packageName, R.layout.live_card).apply {
            setImageViewBitmap(R.id.live_tile, renderTile(iconRes, tileColor))

            setTextViewText(R.id.live_train, card.trainNo.ifBlank { "行程" })
            setTextColor(R.id.live_train, cPrimary)

            setImageViewBitmap(
                R.id.live_pill,
                renderPill(card.statusShort.ifBlank { card.statusLabel }, pillColor, onPill),
            )

            setTextViewText(R.id.live_seat, card.seat.ifBlank { "座位待确认" })
            setTextColor(R.id.live_seat, cMeta)

            setTextViewText(
                R.id.live_gate,
                if (card.gate.isBlank()) "" else "${card.gateLabel} ${card.gate}",
            )
            setTextColor(R.id.live_gate, cMeta)

            setTextViewText(R.id.live_from, card.fromStation.ifBlank { "—" })
            setTextColor(R.id.live_from, cPrimary)

            setTextViewText(R.id.live_depart_time, card.timeText)
            setTextColor(R.id.live_depart_time, cSecondary)

            setTextViewText(R.id.live_to, card.toStation.ifBlank { "—" })
            setTextColor(R.id.live_to, cPrimary)

            setTextViewText(R.id.live_arrive_time, card.arriveTimeText)
            setTextColor(R.id.live_arrive_time, cSecondary)

            // 行程轨道：起点实心点跟状态色，行进段按 progress 填充
            setImageViewBitmap(R.id.live_track, renderTrack(pillColor, card.progress))
        }

        // 折叠态：单行，同样带场景图标
        val small = RemoteViews(context.packageName, R.layout.live_card_small).apply {
            setImageViewResource(R.id.live_small_icon, iconRes)
            setTextViewText(R.id.live_small_text, card.singleLine().ifBlank { "行程进行中" })
            setTextColor(R.id.live_small_text, cPrimary)
        }

        // 胶囊上的滚动文字：车次 + 时刻，尽量短
        val capsuleText = buildString {
            append(card.trainNo.ifBlank { "行程" })
            if (card.timeText.isNotBlank()) append(" ").append(card.timeText)
        }

        val capsuleBundle = Bundle().apply {
            putInt("notification.live.capsuleStatus", 1) // 1=进行中, 2=结束
            putInt("notification.live.capsuleType", 1)
            putString("notification.live.capsuleContent", capsuleText)
            putString("notification.live.capsuleTitle", capsuleText)
            putParcelable(
                "notification.live.capsuleIcon",
                Icon.createWithBitmap(drawTypeIcon(iconRes, Color.WHITE)),
            )
            putInt("notification.live.capsuleBgColor", rgb)
            putInt("notification.live.capsuleContentColor", Color.WHITE)
            // ★ 关键：把自定义 RemoteViews 作为展开卡片交还 Flyme，样式完全由我们掌控
            putParcelable("notification.live.capsule.content.remote.view", big)
        }
        val liveExtras = Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 0) // 0=创建/更新
            putInt("notification.live.type", 10)
            putBundle("notification.live.capsule", capsuleBundle)
        }

        // 注意：不设置 setOnlyAlertOnce —— Flyme 依靠通知持续处于「活跃提醒」态来识别实况通知，
        // 一旦置位该 flag，系统会不再渲染实况胶囊。减少打扰改由「内容去重」实现（见 show()）。
        // 不调用 setCustomHeadsUpContentView —— 避免每次刷新弹 heads-up 横幅。
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(if (card.isFlight) R.drawable.ic_flight_card else R.drawable.ic_train_card)
            .setContentTitle(card.trainNo)
            .setContentText(card.statusLabel)
            .setOngoing(true)
            .setAutoCancel(false)
            .addExtras(liveExtras)
            // 标准通知栏兜底：折叠看 small，展开看 big
            .setCustomContentView(small)
            .setCustomBigContentView(big)
            .build()

        try {
            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "发送 Flyme 实况失败: ${e.message}")
            showFallback(card)
        }
    }

    /** 非 Flyme 降级：普通常驻通知（任何机型都能看到） */
    private fun showFallback(card: LiveCard) {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(if (card.isFlight) R.drawable.ic_flight_card else R.drawable.ic_train_card)
            .setContentTitle("${card.trainNo}  ${card.statusLabel}")
            .setContentText(
                buildString {
                    if (card.route.isNotBlank()) append(card.route).append("  ")
                    if (card.seat.isNotBlank()) append(card.seat).append("  ")
                    if (card.gate.isNotBlank()) append("${card.gateLabel}${card.gate}")
                }.trim(),
            )
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        nm.notify(NOTIFICATION_ID, builder.build())
    }

    /** 系统是否深色模式（决定卡片文字用深色还是浅色） */
    private fun isNightMode(): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    /** 把场景图标（火车/飞机）绘制成纯色 Bitmap，供胶囊小图标使用 */
    private fun drawTypeIcon(resId: Int, color: Int): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val drawable = ContextCompat.getDrawable(context, resId) ?: return bmp
        drawable.setTint(color)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bmp
    }

    /**
     * 状态胶囊：圆角实心底 + 文字，整块画成一张位图。
     *
     * 为什么不直接用 TextView + 背景色：Flyme 渲染展开卡片时会重设
     * 单个 TextView 的颜色，只有「像素」不受它控制，所以字和底一起画。
     */
    private fun renderPill(text: String, bg: Int, fg: Int): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * dm.scaledDensity
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val padH = 9f * d
        val padV = 3.4f * d
        val fm = paint.fontMetrics
        val textW = paint.measureText(text)
        val textH = fm.descent - fm.ascent
        val w = ceil(textW + padH * 2).toInt().coerceAtLeast((26 * d).toInt())
        val h = ceil(textH + padV * 2).toInt()

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
        // 半径取半高 → 完整胶囊形，与设计稿一致
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), h / 2f, h / 2f, bgPaint)

        paint.color = fg
        c.drawText(text, padH, padV - fm.ascent, paint)
        return bmp
    }

    /** 标题行场景图标块：状态色圆角方块 + 白色火车/飞机 */
    private fun renderTile(iconRes: Int, bg: Int): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val size = (24 * d).toInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 8 * d, 8 * d, bgPaint)

        val drawable = ContextCompat.getDrawable(context, iconRes) ?: return bmp
        val inner = (14 * d).toInt()
        val off = (size - inner) / 2
        drawable.setTint(Color.WHITE)
        drawable.setBounds(off, off, off + inner, off + inner)
        drawable.draw(c)
        return bmp
    }

    /**
     * 行程轨道：起点实心点（状态色）→ 灰底 + 已行进段 → 终点空心环。
     *
     * 画成位图而不是用 ProgressBar：SystemUI 的 theme 会给 ProgressBar
     * 套 progressTint，颜色不受控；位图则完全按设计稿来。
     */
    private fun renderTrack(dotColor: Int, progress: Int): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val w = (64 * d).toInt()
        val h = (12 * d).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)

        val cy = h / 2f
        val radius = 4f * d        // 端点半径 4dp → 直径 8dp
        val lineH = 1.6f * d
        val x0 = radius
        val x1 = w - radius

        // 轨道底色
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.track_bg)
        }
        c.drawRoundRect(RectF(x0, cy - lineH, x1, cy + lineH), lineH, lineH, bgPaint)

        // 已行进段
        val p = progress.coerceIn(0, 100) / 100f
        if (p > 0f) {
            val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ContextCompat.getColor(context, R.color.track_fg)
            }
            c.drawRoundRect(
                RectF(x0, cy - lineH, x0 + (x1 - x0) * p, cy + lineH),
                lineH, lineH, fgPaint,
            )
        }

        // 起点实心点
        c.drawCircle(x0, cy, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dotColor })

        // 终点空心环
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * d
            color = ContextCompat.getColor(context, R.color.track_ring)
        }
        c.drawCircle(x1, cy, radius - 0.8f * d, ring)
        return bmp
    }

    fun cancel() {
        nm.cancel(NOTIFICATION_ID)
        lastSignature = null
    }
}
