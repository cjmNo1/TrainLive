package com.uinnova.trainlive.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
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
 * 行程实况胶囊 —— 核心类。
 *
 * 原理（来自 Flyme 公开能力，PinMe / starSchedule 同款）：
 * 给 Notification 塞一组 notification.live.* 的 Bundle extras，
 * 系统识别为「实况通知」，在锁屏底部、状态栏、息屏显示成胶囊/卡片。
 * 同一个 notificationId 反复 notify 即可实时刷新内容（倒计时），cancel 即消失。
 *
 * 降级策略：非 Flyme / 实况关闭 → 普通常驻通知，保证任何机型都能看到提醒。
 */
class LiveCapsule(private val context: Context) {

    private val nm = context.getSystemService<NotificationManager>()!!
    private val capsuleColor = "#FF6D00" // 橙色胶囊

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
     * 显示/刷新实况胶囊。
     *
     * @param title 标题，如「G1234 北京南→上海虹桥」
     * @param subtitle 副标题，如「08车12A号 · 检票口A12」
     * @param countdown 倒计时文案，如「距发车 01:23:45」或「列车已发车」
     * @param arrived 是否已到达，到达则取消通知
     */
    fun show(title: String, subtitle: String, countdown: String, arrived: Boolean) {
        show(title, subtitle, countdown, capsuleColor, arrived)
    }

    /**
     * 状态化展示：胶囊颜色随行程状态变化（橙/蓝/绿/红/灰）。
     * 这是升级版的核心——胶囊不只是倒计时，而是反映实时状态。
     */
    fun show(
        title: String,
        subtitle: String,
        countdown: String,
        statusColor: String,
        arrived: Boolean,
    ) {
        if (arrived) {
            cancel()
            return
        }
        if (isFlymeLiveAvailable()) {
            showFlyme(title, subtitle, countdown, statusColor)
        } else {
            showFallback(title, subtitle, countdown)
        }
    }

    private fun showFlyme(
        title: String,
        subtitle: String,
        countdown: String,
        statusColor: String = capsuleColor,
    ) {
        val rgb = Color.parseColor(statusColor)
        val textColor = Color.WHITE

        // 胶囊小图标（圆环），用代码画一个，避免引入 drawable 资源
        val iconBitmap = drawRingIcon(textColor)
        val capsuleBundle = Bundle().apply {
            putInt("notification.live.capsuleStatus", 1) // 1=进行中, 2=结束
            putInt("notification.live.capsuleType", 1)
            putString("notification.live.capsuleContent", countdown) // 胶囊上滚动的文字
            putString("notification.live.capsuleTitle", countdown)
            putParcelable("notification.live.capsuleIcon", Icon.createWithBitmap(iconBitmap))
            putInt("notification.live.capsuleBgColor", rgb)
            putInt("notification.live.capsuleContentColor", textColor)
        }
        val liveExtras = Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 0) // 0=创建/更新
            putInt("notification.live.type", 10)
            putBundle("notification.live.capsule", capsuleBundle)
            putInt("notification.live.contentColor", textColor)
        }

        // 展开后的大卡片：标题 / 副标题 / 倒计时
        // 背景色在 XML 里写死深色，状态色只用于「左侧色条 + 倒计时文字」，
        // 这样即使系统用自身容器（白底）渲染 heads-up，白字依然清晰可读。
        val big = RemoteViews(context.packageName, R.layout.live_card).apply {
            setTextViewText(R.id.live_title, title)
            setTextViewText(R.id.live_subtitle, subtitle)
            setTextViewText(R.id.live_countdown, countdown)
            setInt(R.id.live_accent, "setBackgroundColor", rgb)
        }
        // 锁屏胶囊 / heads-up 横幅（小卡片）
        val small = RemoteViews(context.packageName, R.layout.live_card_small).apply {
            setTextViewText(R.id.live_small_text, "$title · $countdown")
            setInt(R.id.live_accent_small, "setBackgroundColor", rgb)
        }

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_train)
            .setContentTitle(title)
            .setContentText(countdown)
            .setOngoing(true)
            .setAutoCancel(false)
            // 关键：同一个 id 刷新时不再重复弹横幅/震动，只首次提醒一次
            .setOnlyAlertOnce(true)
            .addExtras(liveExtras)
            .setCustomContentView(big)
            .setCustomBigContentView(big)
            .setCustomHeadsUpContentView(small)
            .build()

        try {
            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "发送 Flyme 实况失败: ${e.message}")
            showFallback(title, subtitle, countdown)
        }
    }

    /** 非 Flyme 降级：普通常驻通知（任何机型都能看到） */
    private fun showFallback(title: String, subtitle: String, countdown: String) {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_train)
            .setContentTitle("$title  $countdown")
            .setContentText(subtitle)
            .setOngoing(true)
            .setAutoCancel(false)
            // 关键：降级通知同样只首次提醒，后续 10 秒刷新静默更新
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        nm.notify(NOTIFICATION_ID, builder.build())
    }

    /** 画一个圆环当胶囊图标 */
    private fun drawRingIcon(color: Int): Bitmap {
        val size = 64
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            this.color = color
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f - 8f, paint)
        return bmp
    }

    fun cancel() {
        nm.cancel(NOTIFICATION_ID)
    }
}
