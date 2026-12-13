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
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.uinnova.trainlive.R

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
        val dot = drawDot(rgb)

        // 卡片背景透明，由 Flyme 的圆角容器当底（避免「大圈套小圈」）。
        // 容器明暗跟随系统，因此文字色也要跟着切换，否则深色模式会黑字黑底。
        val night = isNightMode()
        val cPrimary = if (night) Color.WHITE else Color.parseColor("#FF16181C")
        val cSecondary = if (night) Color.parseColor("#FFB9BEC6") else Color.parseColor("#FF5A6068")
        val cTertiary = if (night) Color.parseColor("#FF9AA0A8") else Color.parseColor("#FF8A8F98")
        val cMeta = if (night) Color.parseColor("#FFE8EAED") else Color.parseColor("#FF33363B")

        // 展开卡片 = 自定义 RemoteViews，通过 notification.live.capsule.content.remote.view
        // 交给 Flyme 渲染。只做排版、不画底，天然贴合系统卡片。
        // 内容压成 3 行：系统对展开区域有固定高度，4 行会把座位行挤出可视区。
        val big = RemoteViews(context.packageName, R.layout.live_card).apply {
            setImageViewBitmap(R.id.live_dot, dot)

            setTextViewText(R.id.live_status, card.statusLabel)
            setTextColor(R.id.live_status, cSecondary)

            setTextViewText(R.id.live_time, card.timeText)
            setTextColor(R.id.live_time, cTertiary)

            setTextViewText(R.id.live_train, card.trainNo.ifBlank { "行程" })
            setTextColor(R.id.live_train, cPrimary)

            setTextViewText(
                R.id.live_route,
                card.route.ifBlank { if (card.trainNo.isBlank()) "" else "行程进行中" },
            )
            setTextColor(R.id.live_route, cSecondary)

            setTextViewText(R.id.live_seat, card.seat.ifBlank { "座位待确认" })
            setTextColor(R.id.live_seat, cMeta)

            setTextViewText(
                R.id.live_gate,
                if (card.gate.isBlank()) "" else "${card.gateLabel} ${card.gate}",
            )
            setTextColor(R.id.live_gate, cMeta)
        }

        // 折叠态：单行
        val small = RemoteViews(context.packageName, R.layout.live_card_small).apply {
            setImageViewBitmap(R.id.live_small_dot, dot)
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
                Icon.createWithBitmap(drawRingIcon(Color.WHITE)),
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
            .setSmallIcon(R.drawable.ic_stat_train)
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
            .setSmallIcon(R.drawable.ic_stat_train)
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

    /** 实心圆点（状态指示），按屏幕密度出图，避免拉伸模糊 */
    private fun drawDot(color: Int): Bitmap {
        val density = context.resources.displayMetrics.density
        val size = (10 * density).toInt().coerceAtLeast(6)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = color
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        return bmp
    }

    /** 画一个圆环当胶囊图标（图省事，不引入 drawable） */
    private fun drawRingIcon(color: Int): Bitmap {
        val size = 64
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7f
            this.color = color
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f - 9f, paint)
        return bmp
    }

    fun cancel() {
        nm.cancel(NOTIFICATION_ID)
        lastSignature = null
    }
}
