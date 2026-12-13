package com.xiaoyu.trainlive.capture

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.util.LiveTextParser

/**
 * ★ 识屏核心：无障碍读屏服务。
 *
 * 不截图、不调 AI、零 Key —— 识屏全程在本地完成，不把界面文字发到任何地方。
 * 直接读订票 App（智行/12306/高铁管家等）界面上的文字节点，
 * 配置里已用 packageNames 限定只监听这些 App。
 *
 * 两类输出：
 *  1. 动态状态（检票口/晚点/状态）→ TripStore
 *  2. 订单页的完整行程（车次+时间+站名）→ 存本地，并重排闹钟
 */
class ScreenReaderService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            -> Unit
            else -> return
        }

        val root = rootInActiveWindow ?: return
        val text = StringBuilder()
        collectText(root, text, 0)
        if (text.isBlank()) return

        val content = text.toString()

        // 1) 动态状态（受场景开关控制）
        val state: TripLiveState? = LiveTextParser.parse(content, SOURCE)
        if (state != null && SceneSwitch.isEnabled(state.kind, this)) {
            TripStore.putLiveState(state)
            Log.d(TAG, "读屏动态: ${state.kind} ${state.trainNo} ${state.status.label} gate=${state.gate}")
        } else if (state != null) {
            Log.d(TAG, "场景 ${state.kind.label} 已关闭，忽略读屏动态")
        }

        // 2) 完整行程抓拍：订单页有车次+时间就存本地，并触发重排闹钟
        val trip = LiveTextParser.parseFullTrip(content, SOURCE)
        if (trip != null && SceneSwitch.isEnabled(trip.kind, this) && TripPrefs.addCapturedTrip(trip, this)) {
            Log.d(TAG, "抓拍新行程 ${trip.kind} ${trip.trainNo} @${trip.departAt}，重排闹钟")
            TripAlarmScheduler.rescheduleAll(applicationContext)
        }
    }

    /** 递归收集节点文字（含 contentDescription，覆盖图片按钮上的文字），限制深度防卡 */
    private fun collectText(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (node == null || depth > MAX_DEPTH || sb.length > MAX_CHARS) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append(' ') }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append(' ') }
        val count = node.childCount
        for (i in 0 until count) collectText(node.getChild(i), sb, depth + 1)
    }

    override fun onInterrupt() {
        Log.w(TAG, "无障碍读屏服务被中断")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        TripStore.init(applicationContext)
        Log.d(TAG, "无障碍读屏服务已连接（智行/12306/高铁管家等）")
    }

    companion object {
        private const val TAG = "ScreenReader"
        private const val SOURCE = "screen"
        private const val MAX_DEPTH = 12
        private const val MAX_CHARS = 4000
    }
}
