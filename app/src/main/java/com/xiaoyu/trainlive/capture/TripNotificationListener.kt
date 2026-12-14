package com.xiaoyu.trainlive.capture

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStore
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
 * 用户需在系统「通知使用权」设置里授权一次；之后完全无感。
 */
class TripNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (!isPackageAllowed(pkg)) return

        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val content = if (bigText.isNotBlank()) "$title $bigText" else "$title $text"

        // 短信走兜底通道：12306 的发车提醒短信能拼出一趟行程，但**没有日期**，
        // 只能按「时间已过就顺延一天」推，所以只当兜底 —— 主路径仍是订单页识屏，
        // 那边能拿到准确日期、座位和车次。
        if (isSmsPackage(pkg)) {
            captureTripFromSms(content, this)?.let {
                Log.d(TAG, "短信兜底抓拍 [$pkg]: ${it.kind} ${it.trainNo} ${it.fromStation}→${it.toStation}")
            }
            return
        }

        val state = LiveTextParser.parse(content, SOURCE)
        if (state != null && SceneSwitch.isEnabled(state.kind, this)) {
            TripStore.putLiveState(state)
            Log.d(TAG, "通知更新 [$pkg]: ${state.kind} ${state.trainNo} ${state.status.label} seat=${state.seat}")
        } else if (state != null) {
            Log.d(TAG, "场景 ${state.kind.label} 已关闭，忽略通知 [$pkg]")
        }
    }

    private fun isPackageAllowed(pkg: String): Boolean =
        WATCHED_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

    private fun isSmsPackage(pkg: String): Boolean =
        SMS_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

    override fun onListenerConnected() {
        super.onListenerConnected()
        TripStore.init(applicationContext)
        Log.d(TAG, "通知监听服务已连接（智行/12306/高铁管家/航旅纵横等）")
    }

    companion object {
        private const val TAG = "TripNotificationListener"
        private const val SOURCE = "notification"
        private const val SOURCE_SMS = "sms"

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
