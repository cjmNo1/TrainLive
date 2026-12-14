package com.xiaoyu.trainlive.nav

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.xiaoyu.trainlive.R

/**
 * 高德导航实况 —— 和行程实况同一套 Flyme 私有协议（notification.live.*），
 * 单独一条通知（id 3002），不复用行程那条，两者可以同时挂在锁屏上。
 *
 * 渲染内容：
 *  - 大卡：转向箭头 + 「右转 300 米」+「剩余 5.7 公里 · 9 分钟 · 预计 21:35 到达」
 *  - 胶囊：只放「右转300m」这种最短形态（Flyme 状态栏胶囊定宽，约 6 个窄字符）
 *  - 点卡片：拉起高德地图
 *
 * 刷新节流：按「转向 / 段距 10m / 剩余 100m / 剩余时间 10s」取整做签名，
 * 签名没变就不 notify，避免每秒一条被系统限流或胶囊一直闪。
 */
class NavLiveCapsule(
    private val context: Context,
    private val notificationId: Int = NAV_NOTIFICATION_ID,
) {
    private val nm = context.getSystemService<NotificationManager>()!!
    private var lastSignature: String? = null
    private var lastNight: Boolean? = null
    private var postedOnce = false

    companion object {
        private const val TAG = "NavCapsule"
        const val NAV_NOTIFICATION_ID = 3002
        private const val CHANNEL_ID = "nav_live_channel"
        private const val QUIET_CHANNEL_ID = "nav_live_quiet"
        /** 高德蓝：和导航这件事的视觉预期一致，白字压得住 */
        private val ACCENT = Color.parseColor("#FF1472FF")
    }

    init {
        createChannel()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "导航实况",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "高德地图导航中的转向与剩余里程"
                setBypassDnd(true)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)

            val quiet = NotificationChannel(
                QUIET_CHANNEL_ID,
                "导航实况（常驻）",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "非 Flyme 机型的导航常驻通知"
                setShowBadge(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(quiet)
        }
    }

    private fun isNightMode(): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (mode == Configuration.UI_MODE_NIGHT_YES) return true
        val byManager = runCatching {
            val um = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
            um.nightMode == UiModeManager.MODE_NIGHT_YES
        }.getOrDefault(false)
        if (byManager) return true
        return runCatching {
            Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1) == 2
        }.getOrDefault(false)
    }

    private fun isFlymeLiveAvailable(): Boolean {
        if (!Build.MANUFACTURER.equals("meizu", ignoreCase = true)) return false
        val flyme = Build.DISPLAY?.let {
            Regex("""Flyme\s*([0-9]+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } ?: -1
        if (flyme < 11) return false
        if (context.checkSelfPermission("flyme.permission.READ_NOTIFICATION_LIVE_STATE")
            != PackageManager.PERMISSION_GRANTED
        ) {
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
        } catch (e: Throwable) {
            Log.w(TAG, "检测 Flyme 实况开关失败: ${e.message}")
            false
        }
    }

    /** 点卡片 / 胶囊：拉起高德地图；高德不在就退回本 App */
    private fun launchIntent(): PendingIntent {
        val amap = context.packageManager.getLaunchIntentForPackage(AmapLink.MAP_PKG)
            ?: Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(context.packageName, "com.xiaoyu.trainlive.MainActivity"))
        amap.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            amap,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    /**
     * 渲染并推送一版。
     *
     * @param guide 结构化数据；为空表示 Link 还没数据（或不可用），用通知文案兜底
     * @param stale Link 超过 15s 没更新：数据留着，副文案追加「信号弱」
     */
    fun show(guide: NavGuide?, stale: Boolean, fbMain: String, fbSub: String) {
        val night = isNightMode()
        val cPrimary = if (night) Color.WHITE else Color.parseColor("#FF16181C")
        val cSecondary = if (night) Color.parseColor("#FFB9BEC6") else Color.parseColor("#FF5A6068")

        val main: String
        val sub: String
        val arrowId: Int?
        val capsuleText: String
        if (guide != null && guide.state != 0) {
            main = guide.title()
            sub = if (stale) "${guide.subtitle()} · 信号弱" else guide.subtitle()
            arrowId = guide.maneuverId
            capsuleText = guide.capsuleText()
        } else {
            main = fbMain.ifBlank { "正在导航" }
            sub = fbSub
            arrowId = null
            capsuleText = main.take(8)
        }

        val sig = buildString {
            append(guide?.maneuverId ?: "-").append('|')
            append(guide?.segmentMeters?.div(10) ?: "-").append('|')
            append(guide?.remainMeters?.div(100) ?: "-").append('|')
            append(guide?.remainSec?.div(10) ?: "-").append('|')
            append(guide?.state ?: "-").append('|')
            append(stale).append('|').append(night).append('|')
            append(main).append('|').append(sub)
        }
        if (sig == lastSignature && lastNight == night) return
        lastSignature = sig
        lastNight = night

        val big = RemoteViews(context.packageName, R.layout.live_nav_card).apply {
            setImageViewBitmap(R.id.nav_turn, NavArrow.draw(arrowId, cPrimary, dp(40)))
            setTextViewText(R.id.nav_main, main)
            setTextColor(R.id.nav_main, cPrimary)
            setTextViewText(R.id.nav_sub, sub)
            setTextColor(R.id.nav_sub, cSecondary)
        }
        val small = RemoteViews(context.packageName, R.layout.live_nav_small).apply {
            setImageViewBitmap(R.id.nav_small_icon, NavArrow.draw(arrowId, cPrimary, dp(16)))
            setTextViewText(R.id.nav_small_text, "$main · $sub")
            setTextColor(R.id.nav_small_text, cPrimary)
        }

        val flyme = isFlymeLiveAvailable()
        val pi = launchIntent()
        val builder = NotificationCompat.Builder(
            context,
            if (flyme) CHANNEL_ID else QUIET_CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_nav_card)
            .setContentTitle(main)
            .setContentText(sub)
            .setContentIntent(pi)
            .setVisibility(android.app.Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCustomContentView(small)
            .setCustomBigContentView(big)

        if (flyme) {
            val capsuleBundle = Bundle().apply {
                putInt("notification.live.capsuleStatus", 1)
                putInt("notification.live.capsuleType", 1)
                putString("notification.live.capsuleContent", capsuleText)
                putString("notification.live.capsuleTitle", capsuleText)
                putParcelable(
                    "notification.live.capsuleIcon",
                    Icon.createWithBitmap(NavArrow.draw(arrowId, Color.WHITE, dp(18))),
                )
                putInt("notification.live.capsuleBgColor", ACCENT)
                putInt("notification.live.capsuleContentColor", Color.WHITE)
                putParcelable("notification.live.capsule.content.remote.view", big)
            }
            val liveExtras = Bundle().apply {
                putBoolean("is_live", true)
                putInt("notification.live.operation", 0)
                putInt("notification.live.type", 10)
                putParcelable("notification.live.capsule.click_launch_pending_intent", pi)
                putBundle("notification.live.capsule", capsuleBundle)
            }
            builder.addExtras(liveExtras)
        }
        // 和行程实况一样：不设 setOnlyAlertOnce（Flyme 靠持续活跃识别实况），
        // 首次之后的刷新全部静默。
        if (postedOnce) builder.setSilent(true)

        try {
            nm.notify(notificationId, builder.build())
            postedOnce = true
        } catch (e: Throwable) {
            Log.e(TAG, "发送导航实况失败: ${e.message}")
        }
    }

    fun cancel() {
        runCatching { nm.cancel(notificationId) }
        lastSignature = null
        lastNight = null
        postedOnce = false
    }
}
