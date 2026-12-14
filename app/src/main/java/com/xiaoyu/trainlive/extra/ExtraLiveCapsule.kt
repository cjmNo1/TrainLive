package com.xiaoyu.trainlive.extra

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.xiaoyu.trainlive.R

/**
 * 扩展实况（音乐 / 验证码 / 消息 / 下载 / 通话）共用的通知渲染器。
 *
 * 与 [com.xiaoyu.trainlive.notification.LiveCapsule]、[com.xiaoyu.trainlive.nav.NavLiveCapsule]
 * 同一套 Flyme 私有协议（notification.live.*），只是每条功能各占一个通知 id，
 * 这样状态栏下可以同时挂「行程 + 导航 + 音乐 + 验证码」多行，互不覆盖。
 */
class ExtraLiveCapsule(
    private val context: Context,
    val notificationId: Int,
    private val channelId: String,
    private val channelName: String,
    private val channelDesc: String,
    private val quietChannelId: String,
    private val smallIconRes: Int,
    private val accent: Int,
) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var lastSignature: String? = null
    private var lastNight: Boolean? = null
    private var postedOnce = false

    init {
        createChannels()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_HIGH).apply {
                description = channelDesc
                setBypassDnd(true)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)

            val quiet = NotificationChannel(quietChannelId, "$channelName（常驻）", NotificationManager.IMPORTANCE_LOW).apply {
                description = "非 Flyme 机型的常驻通知"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(quiet)
        }
    }

    /**
     * 推送/刷新一条实况。
     *
     * @param signature 内容签名；签名与明暗模式都没变时跳过 notify，避免无意义刷新
     * @param bindBig 在展开卡片 RemoteViews 上填内容（参数 night 决定文字颜色）
     */
    fun show(
        signature: String,
        bigLayout: Int,
        title: String,
        text: String,
        capsuleText: String,
        capsuleIcon: Bitmap,
        smallText: String,
        click: PendingIntent?,
        accentColor: Int = accent,
        /** 夜间胶囊底色；不传则沿用 accentColor */
        nightCapsuleBg: Int? = null,
        ongoing: Boolean = true,
        bindBig: (RemoteViews, Boolean) -> Unit,
    ) {
        val night = FlymeLive.isNight(context)
        if (signature == lastSignature && lastNight == night) return
        lastSignature = signature
        lastNight = night

        val big = RemoteViews(context.packageName, bigLayout).apply { bindBig(this, night) }
        val small = RemoteViews(context.packageName, R.layout.live_extra_small).apply {
            setImageViewBitmap(
                R.id.extra_small_icon,
                ExtraIcons.render(context, smallIconRes, FlymeLive.primary(context), FlymeLive.dp(context, 16)),
            )
            setTextViewText(R.id.extra_small_text, smallText)
            setTextColor(R.id.extra_small_text, FlymeLive.primary(context))
        }

        val flyme = FlymeLive.isAvailable(context)
        val builder = NotificationCompat.Builder(context, if (flyme) channelId else quietChannelId)
            .setSmallIcon(smallIconRes)
            .setColor(accentColor)
            .setContentTitle(title)
            .setContentText(text)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setCustomContentView(small)
            .setCustomBigContentView(big)
        if (click != null) builder.setContentIntent(click)

        if (flyme) {
            val capsuleBundle = Bundle().apply {
                putInt("notification.live.capsuleStatus", 1)
                putInt("notification.live.capsuleType", 1)
                putString("notification.live.capsuleContent", capsuleText)
                putString("notification.live.capsuleTitle", capsuleText)
                putParcelable(
                    "notification.live.capsuleIcon",
                    Icon.createWithBitmap(capsuleIcon),
                )
                putInt(
                    "notification.live.capsuleBgColor",
                    if (night && nightCapsuleBg != null) nightCapsuleBg else accentColor,
                )
                putInt("notification.live.capsuleContentColor", Color.WHITE)
                putParcelable("notification.live.capsule.content.remote.view", big)
            }
            val liveExtras = Bundle().apply {
                putBoolean("is_live", true)
                putInt("notification.live.operation", 0)
                putInt("notification.live.type", 10)
                if (click != null) putParcelable("notification.live.capsule.click_launch_pending_intent", click)
                putBundle("notification.live.capsule", capsuleBundle)
            }
            builder.addExtras(liveExtras)
        }
        if (postedOnce) builder.setSilent(true)

        try {
            nm.notify(notificationId, builder.build())
            postedOnce = true
        } catch (e: Throwable) {
            Log.e(TAG, "发送扩展实况($channelName)失败: ${e.message}")
        }
    }

    fun cancel() {
        runCatching { nm.cancel(notificationId) }
        lastSignature = null
        lastNight = null
        postedOnce = false
    }

    companion object {
        private const val TAG = "ExtraCapsule"
    }
}
