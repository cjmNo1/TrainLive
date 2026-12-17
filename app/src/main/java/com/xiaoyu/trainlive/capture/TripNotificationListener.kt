package com.xiaoyu.trainlive.capture

import android.app.Notification
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.xiaoyu.trainlive.archive.NotificationArchive
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.diag.Diag
import com.xiaoyu.trainlive.extra.ExtraLiveRouter
import com.xiaoyu.trainlive.extra.FlightManager
import com.xiaoyu.trainlive.nav.AmapLink
import com.xiaoyu.trainlive.nav.NavLiveManager
import com.xiaoyu.trainlive.nav.NavNotify
import com.xiaoyu.trainlive.nav.NavSwitch
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.util.LiveTextParser

/**
 * 后台通知监听：抓 12306 / 智行 / 高铁管家推送的「开始检票」「晚点」等动态通知；
 * 另外把 12306 的短信当兜底（短信没有日期，只补一趟行程，状态仍靠订单页与时间推）。
 *
 * 与无障碍读屏互补：
 *  - 读屏：用户主动打开 App 看页面时触发（前台、主动查看）
 *  - 通知监听：App 在后台推送时也能抓到（后台、被动接收）
 *
 * 另外兼任「高德导航实况」的触发器：看见高德导航那条常驻通知 → 去绑 Link SDK，
 * 拿结构化转向/里程推实况；通知消失或出现结束关键词 → 收卡。
 *
 * 用户需在系统「通知使用权」设置里授权一次；之后完全无感。
 */
class TripNotificationListener : NotificationListenerService() {

    private val main = Handler(Looper.getMainLooper())
    private var lastAmapBody = ""
    private var lastAmapLogAt = 0L

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return

        // 所有包名都记一份（不含日志行）：别的 ROM 上 12306 可能不是 com.MobileTicket，
        // 白名单就会静默落空，得靠这份清单反查真实包名
        Diag.seenPackage(pkg)

        // 本地通知归档：无条件记一份原文（带开关），供 App 内按 App/日期/关键词查真实文案。
        // 放在所有解析之前，任何通知都留底；失败在内部吞掉，不影响下面的抓取链路。
        runCatching {
            val n = sbn.notification
            val ex = n?.extras
            val title = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = ex?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
                ?.takeIf { it.isNotBlank() }
                ?: ex?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val label = runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            NotificationArchive.onPosted(sbn, label, title, text)
        }

        // 扩展实况（验证码/取件码、消息）先过一遍；它们各自带开关，不命中就静默
        ExtraLiveRouter.onPosted(this, sbn)

        // 航旅纵横由 FlightManager 专用解析并并入航班行程体系，不再走下面的通用解析，
        // 避免两套解析先后写同一航班的状态、把登机时间/值机柜台冲掉
        if (pkg == FlightManager.PKG) return

        // 高德导航：单独一条链路，不参与行程/短信解析
        if (pkg == AmapLink.MAP_PKG) {
            handleAmap(sbn.notification)
            return
        }

        // ⚠️ 顺序很关键：短信包不在 WATCHED_PACKAGES 里，
        // 先查白名单会把短信整条提前 return 掉（1.18.1 的短信兜底就是这么失效的）
        if (isSmsPackage(pkg)) {
            val smsText = notificationText(sbn)
            if (smsText.isBlank()) {
                Diag.log("短信", "$pkg 通知正文为空，跳过")
                return
            }
            if (!smsText.contains("12306")) {
                Diag.log("短信", "$pkg 非 12306 短信，跳过：${smsText.take(60)}")
                return
            }
            Diag.log("短信", "$pkg 收到 12306 短信：${smsText.take(200)}")
            val trip = captureTripFromSms(smsText, this)
            Diag.log(
                "短信",
                if (trip != null) "兜底成行 ${trip.kind} ${trip.trainNo} ${trip.fromStation}→${trip.toStation}"
                else "未能成行（缺车次/时间/站名，或场景关着，或这趟已存过）",
            )
            return
        }

        if (!isPackageAllowed(pkg)) return

        val content = notificationText(sbn)
        if (content.isBlank()) {
            Diag.log("通知", "$pkg 命中白名单，但标题+正文都是空（可能只有自定义布局），跳过")
            return
        }
        Diag.log("通知", "$pkg：${content.take(200)}")

        val state = LiveTextParser.parse(content, SOURCE)
        if (state == null) {
            Diag.log("通知", "$pkg 未识别到车次/航班号")
            return
        }
        if (!SceneSwitch.isEnabled(state.kind, this)) {
            Diag.log("通知", "$pkg 被拦：场景 ${state.kind.label} 已关闭")
            return
        }
        TripStore.putLiveState(state)
        Diag.log("通知", "状态→${state.kind} ${state.trainNo} ${state.status.label} seat=${state.seat}")
        Log.d(TAG, "通知更新 [$pkg]: ${state.kind} ${state.trainNo} ${state.status.label} seat=${state.seat}")
    }

    /** 高德导航通知 → 启动/刷新/结束导航实况 */
    private fun handleAmap(n: Notification?) {
        if (n == null) return
        if (!NavSwitch.isEnabled(this)) return
        if (NavNotify.isEnd(n)) {
            Diag.log("导航", "识别到高德「导航结束」通知")
            NavLiveManager.stop()
            return
        }
        val body = NavNotify.body(n)
        if (!NavNotify.isNav(n)) {
            Diag.log("导航", "高德通知未识别为导航中（正文=${body.take(80)}）")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (body != lastAmapBody && now - lastAmapLogAt > 3_000L) {
            lastAmapBody = body
            lastAmapLogAt = now
            Diag.log("高德", "通知：${body.take(300)}")
        }
        val fb = NavNotify.fallback(n)
        NavLiveManager.start(this, fb.main, fb.sub)
    }

    /**
     * 高德撤掉通知（导航结束/退出）：延迟 1.5 秒确认一下，
     * 因为有些版本更新通知会先 remove 再 post，确认没新的导航通知才收卡。
     */
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        runCatching { NotificationArchive.onRemoved(sbn) }
        if (sbn.packageName != AmapLink.MAP_PKG) return
        if (!NavLiveManager.isRunning()) return
        main.postDelayed({
            val stillNav = runCatching {
                activeNotifications?.any { s ->
                    s.packageName == AmapLink.MAP_PKG && s.notification?.let { NavNotify.isNav(it) } == true
                } == true
            }.getOrDefault(false)
            if (!stillNav) NavLiveManager.stop()
        }, 1_500L)
    }

    private fun notificationText(sbn: StatusBarNotification): String {
        val extras = sbn.notification.extras ?: return ""
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString(" ") { it.toString() }.orEmpty()
        return when {
            bigText.isNotBlank() -> "$title $bigText"
            lines.isNotBlank() -> "$title $lines"
            else -> "$title $text"
        }.trim()
    }

    private fun isPackageAllowed(pkg: String): Boolean =
        WATCHED_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

    private fun isSmsPackage(pkg: String): Boolean =
        SMS_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        Diag.init(applicationContext)
        TripStore.init(applicationContext)
        NotificationArchive.init(applicationContext)
        val active = runCatching { activeNotifications }.getOrNull()
            ?.map { it.packageName }?.distinct()?.take(12).orEmpty()
        Diag.log("服务", "通知监听已连接；当前通知来自：${active.joinToString(",").ifBlank { "（无）" }}")
        Log.d(TAG, "通知监听服务已连接（智行/12306/高铁管家/航旅纵横等）")
    }

    override fun onListenerDisconnected() {
        connected = false
        Diag.log("服务", "通知监听被断开（授权被撤或服务被回收）")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TripNotificationListener"
        private const val SOURCE = "notification"
        private const val SOURCE_SMS = "sms"

        /** 监听服务是否真的连着（和「设置里开着」不是一回事） */
        @Volatile
        var connected: Boolean = false
            private set

        // 智行为主 + 12306/高铁管家/航旅纵横/携程/去哪儿（子串匹配，大小写无关）
        private val WATCHED_PACKAGES = listOf(
            "yipiao",       // com.yipiao 智行火车票（用户主用）
            "mobileticket", // com.MobileTicket 铁路12306
            "gtgj",         // 高铁管家
            "umetrip",      // 航旅纵横 com.umetrip.android.msky.app（子串匹配）
            "ctrip",        // 携程
            "qunar",        // 去哪儿
        )

        // 短信（兜底）：Flyme 是 com.android.mms，另两家给其他 ROM 留口
        private val SMS_PACKAGES = listOf(
            "com.android.mms",
            "com.meizu.flyme.mms",
            "com.google.android.apps.messaging",
            "mms",
        )

        /**
         * 短信兜底：从一条 12306 短信里拼出一趟行程。
         *
         * 只在正文里出现「12306」时才认（12306 短信签名是「[铁路12306]」），
         * 避免私人短信里随便一个四位数被当成车次。
         *
         * 返回非 null 表示确实新增了一趟行程。
         */
        internal fun captureTripFromSms(content: String, ctx: Context): Trip? {
            if (!content.contains("12306")) return null
            val trip = LiveTextParser.parseFullTrip(content, SOURCE_SMS) ?: return null
            if (!SceneSwitch.isEnabled(trip.kind, ctx)) return null
            if (!TripPrefs.addCapturedTrip(trip, ctx)) return null
            TripAlarmScheduler.rescheduleAll(ctx)
            return trip
        }
    }
}
