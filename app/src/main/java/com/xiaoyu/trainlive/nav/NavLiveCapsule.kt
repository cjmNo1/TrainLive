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
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.xiaoyu.trainlive.R

/**
 * 高德导航实况 —— 和行程实况同一套 Flyme 私有协议（notification.live.*），
 * 单独一条通知（id 3002），不复用行程那条，两者可以同时挂在锁屏上。
 *
 * 渲染内容（方案 C「iOS 实况风 · 分栏层次」）：
 *  - 大卡顶栏：蓝色小方标 +「高德地图 · 导航中」 / 右侧「9 分钟」
 *  - 大卡中间：26sp 特大粗体「右转 300 米」+ 下一段路名，右侧浅蓝圆角方块里的转向箭头
 *  - 大卡底栏：细线分隔，「剩余 5.7 公里」 / 「21:35 到达」
 *  - 胶囊：只放「右转300m」这种最短形态（Flyme 状态栏胶囊定宽，约 6 个窄字符），深色底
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

        // 方案 C · 亮色
        private val L_INK = Color.parseColor("#FF16181C")
        private val L_SUB = Color.parseColor("#FF5A6068")
        private val L_LINE = Color.parseColor("#FFE5E8ED")
        private val L_BOX_BG = Color.parseColor("#FFE9F1FF")
        private val L_ARROW = Color.parseColor("#FF1472FF")
        /** 胶囊 82% 深色（与设计稿 rgba(14,20,30,.82) 一致） */
        private val L_CAP_BG = 0xD10E141E.toInt()
        private val L_CAP_ICON = Color.parseColor("#FF4DA3FF")

        // 方案 C · 夜间
        private val D_INK = Color.parseColor("#FFF2F5F9")
        private val D_BOLD = Color.parseColor("#FFEAF0F8")
        private val D_SUB = Color.parseColor("#FF9EABBD")
        private val D_TOP = Color.parseColor("#FF8FA0B5")
        private val D_LINE = 0x1FFFFFFF
        private val D_BOX_BG = 0x331472FF
        private val D_ARROW = Color.parseColor("#FF7FB4FF")
        /** 夜间胶囊：设计稿是 14% 白，Flyme 胶囊底色不一定吃 alpha，用等效果深灰实色兜底 */
        private val D_CAP_BG = Color.parseColor("#FF2C3645")
        private val D_CAP_ICON = Color.parseColor("#FF6BB2FF")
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
        val ink = if (night) D_INK else L_INK
        val boldInk = if (night) D_BOLD else L_INK
        val secondary = if (night) D_SUB else L_SUB
        val topColor = if (night) D_TOP else L_SUB
        val lineColor = if (night) D_LINE else L_LINE
        val boxBg = if (night) D_BOX_BG else L_BOX_BG
        val arrowColor = if (night) D_ARROW else L_ARROW
        val capBg = if (night) D_CAP_BG else L_CAP_BG
        val capIcon = if (night) D_CAP_ICON else L_CAP_ICON

        val main: String
        val sub: String
        val arrowId: Int?
        val capsuleText: String
        val src: String
        val duration: String
        val remain: String?
        val eta: String?
        if (guide != null && guide.state != 0) {
            main = guide.title()
            val baseSub = guide.subLine()
            sub = when {
                !stale -> baseSub
                baseSub.isBlank() -> "信号弱"
                else -> "$baseSub · 信号弱"
            }
            arrowId = guide.maneuverId
            capsuleText = guide.capsuleText()
            src = if (guide.arrived) "高德地图 · 已到达" else "高德地图 · 导航中"
            duration = guide.durationText()
            remain = guide.remainText()
            eta = if (guide.arrived) null else guide.eta()
        } else {
            main = fbMain.ifBlank { "正在导航" }
            sub = fbSub
            arrowId = null
            capsuleText = main.take(8)
            src = "高德地图 · 导航中"
            duration = ""
            remain = null
            eta = null
        }

        val sig = buildString {
            append(guide?.maneuverId ?: "-").append('|')
            append(guide?.segmentMeters?.div(10) ?: "-").append('|')
            append(guide?.remainMeters?.div(100) ?: "-").append('|')
            append(guide?.remainSec?.div(10) ?: "-").append('|')
            append(guide?.state ?: "-").append('|')
            append(stale).append('|').append(night).append('|')
            append(main).append('|').append(sub).append('|')
            append(duration).append('|').append(remain).append('|').append(eta)
        }
        if (sig == lastSignature && lastNight == night) return
        lastSignature = sig
        lastNight = night

        val big = RemoteViews(context.packageName, R.layout.live_nav_card).apply {
            // 顶栏来源小方标：高德蓝圆角方块 + 白箭头
            setImageViewBitmap(
                R.id.nav_src_icon,
                NavArrow.drawBoxed(arrowId, Color.WHITE, ACCENT, dp(14), dp(3.5f.toInt()).toFloat(), 0.72f),
            )
            setTextViewText(R.id.nav_src, src)
            setTextColor(R.id.nav_src, topColor)
            setTextViewText(R.id.nav_duration, duration)
            setTextColor(R.id.nav_duration, topColor)
            setTextViewText(R.id.nav_main, main)
            setTextColor(R.id.nav_main, ink)
            setTextViewText(R.id.nav_sub, sub)
            setTextColor(R.id.nav_sub, secondary)
            setViewVisibility(R.id.nav_sub, if (sub.isBlank()) View.GONE else View.VISIBLE)
            // 右侧 62dp 圆角方块（亮色浅蓝 / 夜间半透明蓝）+ 箭头
            setImageViewBitmap(
                R.id.nav_turn,
                NavArrow.drawBoxed(arrowId, arrowColor, boxBg, dp(48), dp(14).toFloat(), 0.58f),
            )
            setInt(R.id.nav_divider, "setBackgroundColor", lineColor)
            val showBottom = remain != null || eta != null
            setViewVisibility(R.id.nav_bottom, if (showBottom) View.VISIBLE else View.GONE)
            setTextViewText(R.id.nav_remain, remain ?: "")
            setTextColor(R.id.nav_remain, boldInk)
            setTextViewText(R.id.nav_eta, eta ?: "")
            setTextColor(R.id.nav_eta, boldInk)
            setTextViewText(R.id.nav_eta_suffix, if (eta != null) " 到达" else "")
            setTextColor(R.id.nav_eta_suffix, secondary)
        }
        val smallText = listOf(main, sub).filter { it.isNotBlank() }.joinToString(" · ")
        val small = RemoteViews(context.packageName, R.layout.live_nav_small).apply {
            setImageViewBitmap(R.id.nav_small_icon, NavArrow.draw(arrowId, arrowColor, dp(16)))
            setTextViewText(R.id.nav_small_text, smallText)
            setTextColor(R.id.nav_small_text, ink)
        }

        val flyme = isFlymeLiveAvailable()
        val pi = launchIntent()
        val builder = NotificationCompat.Builder(
            context,
            if (flyme) CHANNEL_ID else QUIET_CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_nav_card)
            .setContentTitle(main)
            .setContentText(listOfNotNull(duration, remain, eta?.let { "$it 到达" }).joinToString(" · ").ifBlank { sub })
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
                    Icon.createWithBitmap(NavArrow.draw(arrowId, capIcon, dp(18))),
                )
                putInt("notification.live.capsuleBgColor", capBg)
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
