package com.xiaoyu.trainlive.notification

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripStatus

/**
 * 充电实况：电池广播直接驱动，不走日历、不联网。
 *
 * 终点是「100%」这个确定的值，所以进度条就是电量本身 —— 与火车那套
 * 「抓一次终点 + 本地推算」是同一个思路，只是数据源换成了系统广播。
 *
 * BATTERY_CHANGED 是 sticky 广播、且不允许在 Manifest 里静态注册，
 * 因此在 [com.xiaoyu.trainlive.TrainLiveApp] 里动态注册。进程重建后
 * sticky 广播会立刻回送当前电量，状态能自动恢复。
 */
class ChargingLive(private val context: Context) {

    private val capsule = LiveCapsule(context, NOTIFICATION_ID, foreground = false)
    private val handler = Handler(Looper.getMainLooper())
    /** 本轮插入充电的时刻，卡片上显示「从几点开始充」 */
    private var startedAt = 0L
    /** 充满后的收尾定时器：显示一会儿「已充满」，再自动撤下 */
    private var fullCancel: Runnable? = null

    companion object {
        private const val TAG = "ChargingLive"
        /** 充电用自己的通知 id，避免覆盖前台服务那条实况 */
        const val NOTIFICATION_ID = 3002
        /** 充满后再挂多久撤卡片 */
        private const val FULL_TAIL_MS = 2 * 60_000L
    }

    /**
     * 开关刚打开时主动读一次当前电量。
     *
     * sticky 广播只在注册时回送一次，之后用户开了开关并不会再收到广播；
     * 不主动读就会出现「开关打开了，但正在充电也不显示」。
     */
    fun refresh() {
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (sticky != null) onBattery(sticky) else stop()
    }

    /** 收到电池广播时调用（含 ACTION_BATTERY_CHANGED 的 sticky 首次回调） */
    fun onBattery(intent: Intent) {
        if (!SceneSwitch.isEnabled(TripKind.CHARGING, context)) {
            stop()
            return
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        if (level < 0) return
        val pct = (level * 100 / scale).coerceIn(0, 100)

        val status = intent.getIntExtra(
            BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN,
        )
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING
        val full = status == BatteryManager.BATTERY_STATUS_FULL && plugged != 0
        if (!charging && !full) {
            stop()
            return
        }

        fullCancel?.let { handler.removeCallbacks(it); fullCancel = null }
        if (startedAt <= 0L) startedAt = System.currentTimeMillis()
        if (full) {
            fullCancel = Runnable { stop() }.also { handler.postDelayed(it, FULL_TAIL_MS) }
        }

        val mode = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "无线充电"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB 充电"
            BatteryManager.BATTERY_PLUGGED_AC -> "快充"
            else -> "充电中"
        }
        capsule.show(buildCard(pct, full, mode), arrived = false)
    }

    /** 拔电 / 关闭开关 / 进程退出：撤下通知并清掉本轮状态 */
    fun stop() {
        startedAt = 0L
        fullCancel?.let { handler.removeCallbacks(it); fullCancel = null }
        capsule.cancel()
    }

    private fun buildCard(pct: Int, full: Boolean, mode: String): LiveCard {
        val startText = if (startedAt > 0) DateFormat.format("HH:mm", startedAt).toString() else ""
        return LiveCard(
            trainNo = "充电",
            route = "当前 $pct% → 满电",
            seat = "电量 $pct%",
            gate = mode,
            gateLabel = "方式",
            statusLabel = if (full) "已充满 · $pct%" else "充电中 · $pct%",
            statusShort = if (full) "已充满" else "充电中",
            timeText = startText,
            statusColor = if (full) TripStatus.ARRIVED.color else TripStatus.DEPARTED.color,
            fromStation = "当前 $pct%",
            toStation = "满电",
            arriveTimeText = "100%",
            progress = pct,
            trailing = if (full) "已充满" else "还差 ${100 - pct}%",
            scene = TripKind.CHARGING,
        )
    }
}
