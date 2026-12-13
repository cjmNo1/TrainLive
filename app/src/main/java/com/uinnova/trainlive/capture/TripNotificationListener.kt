package com.uinnova.trainlive.capture

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.uinnova.trainlive.data.SceneSwitch
import com.uinnova.trainlive.data.TripStore
import com.uinnova.trainlive.util.LiveTextParser

/**
 * 后台通知监听：抓 12306 / 高铁管家推送的「开始检票」「晚点」等动态通知。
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

        val state = LiveTextParser.parse(content, SOURCE)
        if (state != null && SceneSwitch.isEnabled(state.kind, this)) {
            TripStore.putLiveState(state)
            Log.d(TAG, "通知更新 [$pkg]: ${state.kind} ${state.trainNo} ${state.status.label}")
        } else if (state != null) {
            Log.d(TAG, "场景 ${state.kind.label} 已关闭，忽略通知 [$pkg]")
        }
    }

    private fun isPackageAllowed(pkg: String): Boolean =
        WATCHED_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

    override fun onListenerConnected() {
        super.onListenerConnected()
        TripStore.init(applicationContext)
        Log.d(TAG, "通知监听服务已连接（智行/12306/高铁管家等）")
    }

    companion object {
        private const val TAG = "TripNotificationListener"
        private const val SOURCE = "notification"
        // 智行为主 + 12306/高铁管家等常见订票 App（子串匹配，大小写无关）
        private val WATCHED_PACKAGES = listOf(
            // 交通
            "yipiao",     // com.yipiao 智行火车票（用户主用）
            "mobileticket", // com.MobileTicket 铁路12306
            "gtgj",       // 高铁管家
            "umetrip",    // 航旅纵横 com.umetrip.android.msky.app（子串匹配）
            "ctrip",      // 携程
            "qunar",      // 去哪儿
            // 会议：微信 / 企业微信 / 腾讯会议
            "com.tencent.mm",       // 微信
            "com.tencent.wework",   // 企业微信
            "com.tencent.wemeet",   // 腾讯会议 App
            // 快递
            "sf-express",   // 顺丰 com.sf.activity 等
            "com.sf",
            "jd",           // 京东 / 京东物流
            "cainiao",      // 菜鸟
            "zto",          // 中通
            "yunda",        // 韵达
            "sto",          // 申通
            "yto",          // 圆通
            "jtexpress",    // 极兔
        )
    }
}
