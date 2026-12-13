package com.xiaoyu.trainlive

import android.os.Bundle
import android.text.format.DateFormat
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStatus
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.notification.ChargingLive
import com.xiaoyu.trainlive.notification.LiveCapsule
import com.xiaoyu.trainlive.notification.LiveCard
import com.xiaoyu.trainlive.scheduler.TripMonitorService

/**
 * 演示页：给「装了还没到出行那天」的人先看一眼效果。
 *
 * 实现上刻意不写任何「假渲染」：点一个阶段，就往抓拍行程里塞一趟 **时间刚好对上** 的
 * 演示行程（eventId 取负数），然后拉起 [TripMonitorService]。之后胶囊、通知卡片、
 * 负一屏小组件、首页大卡走的是完全真实的那条链路 —— 状态机按时间自己推，
 * 不存在「演示和真实长得不一样」的可能。
 *
 * 已到站 / 已落地 这两档光靠时间推不出来（到站要由识屏或 12306 通知确认），
 * 所以额外写一条 [TripLiveState] 动态状态顶上。
 */
class DemoActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_demo)
        TripStore.init(applicationContext)

        // —— 火车 ——
        click(R.id.demo_train_before) { train(90, 180, null) }
        click(R.id.demo_train_checking) { train(12, 130, null) }
        click(R.id.demo_train_running) { train(-60, 75, null) }
        click(R.id.demo_train_arrived) { train(-120, -6, TripStatus.ARRIVED) }

        // —— 航班 ——
        click(R.id.demo_flight_waiting) { flight(50, 150, null) }
        click(R.id.demo_flight_boarding) { flight(25, 130, null) }
        click(R.id.demo_flight_takeoff) { flight(-40, 60, null) }
        click(R.id.demo_flight_landed) { flight(-150, -8, TripStatus.LANDED) }

        // —— 电影演出 ——
        // 演示行程用负 eventId，不受「电影演出」开关默认关闭的影响：
        // 用户主动点预览就是想看，哪怕他还没在首页打开这个场景。
        click(R.id.demo_show_before) { show(20, 140) }
        click(R.id.demo_show_running) { show(-30, 90) }
        click(R.id.demo_show_ending) { show(-110, 8) }
        click(R.id.demo_show_done) { show(-140, -6) }
        click(R.id.demo_charging) { chargingPreview() }

        findViewById<TextView>(R.id.demo_stop).setOnClickListener {
            TripPrefs.removeDemoTrips(this)
            TripStore.clearLiveState(TRAIN_NO)
            TripStore.clearLiveState(FLIGHT_NO)
            TripStore.clearLiveState(SHOW_NO)
            runCatching { LiveCapsule(this, ChargingLive.NOTIFICATION_ID, false).cancel() }
            TripMonitorService.start(this) // 让服务下一拍发现没行程，顺手撤下实况与小组件
            toast("演示已结束，行程已清掉")
        }
    }

    private fun click(id: Int, block: () -> Unit) {
        findViewById<TextView>(id).setOnClickListener { block() }
    }

    private fun train(depMin: Long, arrMin: Long, override: TripStatus?) =
        inject(
            flight = false, no = TRAIN_NO,
            from = "北京南", to = "上海虹桥",
            seat = "08车12A号", gate = "6",
            depMin = depMin, arrMin = arrMin, override = override,
            label = "火车",
        )

    private fun flight(depMin: Long, arrMin: Long, override: TripStatus?) =
        inject(
            flight = true, no = FLIGHT_NO,
            from = "首都T3", to = "虹桥T2",
            seat = "32A", gate = "C12",
            depMin = depMin, arrMin = arrMin, override = override,
            label = "航班",
        )

    private fun show(depMin: Long, arrMin: Long) {
        val now = System.currentTimeMillis()
        val trip = Trip(
            eventId = -now,
            trainNo = SHOW_NAME,
            fromStation = "万达影城",
            toStation = "散场",
            departAt = now + depMin * 60_000L,
            arriveAt = now + arrMin * 60_000L,
            seat = "8排12座",
            gate = "3号厅",
            rawTitle = "电影《封神第二部》",
            kind = TripKind.SHOW,
        )
        TripPrefs.addDemoTrip(trip, this)
        TripStore.clearLiveState(SHOW_NO)
        TripMonitorService.start(this)
        TripMonitorService.refresh(this)
        toast("已生成「电影演出」演示，下拉通知栏看看")
    }

    /** 充电只需一张静态快照就能看清卡片长什么样；真机插电会自动换成真实电量 */
    private fun chargingPreview() {
        val card = LiveCard(
            trainNo = "充电",
            route = "当前 62% → 满电",
            seat = "电量 62%",
            gate = "快充",
            gateLabel = "方式",
            statusLabel = "充电中 · 62%",
            statusShort = "充电中",
            timeText = DateFormat.format("HH:mm", System.currentTimeMillis()).toString(),
            statusColor = TripStatus.DEPARTED.color,
            fromStation = "当前 62%",
            toStation = "满电",
            arriveTimeText = "100%",
            progress = 62,
            trailing = "还差 38%",
            scene = TripKind.CHARGING,
        )
        runCatching { LiveCapsule(this, ChargingLive.NOTIFICATION_ID, false).show(card, false) }
        toast("充电预览已显示，点「结束演示」清掉")
    }

    /**
     * 注入一趟演示行程。
     *
     * [depMin] / [arrMin] 是相对**现在**的分钟数：状态机看的就是这两个时间，
     * 所以「往后 12 分钟发车」自然会被推成「正在检票」，「出发 60 分钟」自然变成
     * 「运行中」—— 不需要去改状态机，也不用假装。
     */
    private fun inject(
        flight: Boolean,
        no: String,
        from: String,
        to: String,
        seat: String,
        gate: String,
        depMin: Long,
        arrMin: Long,
        override: TripStatus?,
        label: String,
    ) {
        val now = System.currentTimeMillis()
        val trip = Trip(
            eventId = -now,
            trainNo = no,
            fromStation = from,
            toStation = to,
            departAt = now + depMin * 60_000L,
            arriveAt = now + arrMin * 60_000L,
            seat = seat,
            gate = gate,
            rawTitle = "演示行程",
            kind = if (flight) TripKind.FLIGHT else TripKind.TRAIN,
        )
        TripPrefs.addDemoTrip(trip, this)

        // 上一档写过的动态状态要先清掉，否则「已到站」之后点「运行中」会被它压住
        TripStore.clearLiveState(no)
        if (override != null) {
            TripStore.putLiveState(
                TripLiveState(
                    trainNo = no,
                    gate = gate,
                    seat = seat,
                    status = override,
                    source = "demo",
                    updatedAt = now,
                    kind = trip.kind,
                ),
            )
        }

        TripMonitorService.start(this)
        TripMonitorService.refresh(this)
        toast("已生成「$label」演示，下拉通知栏看看")
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val TRAIN_NO = "G2561"
        private const val FLIGHT_NO = "MU5108"
        private const val SHOW_NO = "封神第二部"
        private const val SHOW_NAME = "封神第二部"
    }
}
