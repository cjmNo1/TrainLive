package com.xiaoyu.trainlive.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.util.Log
import com.xiaoyu.trainlive.capture.ScreenReaderService
import com.xiaoyu.trainlive.capture.TripNotificationListener
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStatus
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.notification.LiveCapsule
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.scheduler.TripMonitorService

/**
 * 测试注入通道（**仅 debug 变体**，release 包不含此类）。
 *
 * 为什么需要它：App 的三路数据源对外部注入都不友好 ——
 *   日历：`adb shell content insert` 需要 WRITE_CALENDAR，shell 没有该权限；
 *   识屏：accessibility 配置里写死了 packageNames 白名单；
 *   通知：`cmd notification post` 发出来的包名是 com.android.shell，被白名单过滤掉。
 * 所以要复现「出发前 / 检票 / 快到站 / 到站后」，只能让 App 自己生成一份假票。
 *
 * 用法（插入的是「识屏抓拍」那条通道，与日历那份走完全相同的融合/状态机路径）：
 *
 *   adb shell am broadcast -a com.xiaoyu.trainlive.DEBUG_FIXTURE \
 *       -p com.xiaoyu.trainlive --es cmd phase --es phase checking
 *
 *   cmd=phase  phase=before|waiting|checking|running|nearing|arrived|gone
 *              kind=train|flight（默认 train）
 *   cmd=trip   手动：--es no G9999 --es from 北京北 --es to 包头 \
 *              --el depIn 10 --el arrIn 190 --es seat 03车06B号 --es gate 3
 *   cmd=live   动态状态：--es no G9999 --es status CHECKING|DELAYED|... \
 *              --es gate 3 --es seat 03车06B号 --ei delay 25
 *   cmd=sms    短信兜底：--es text "短信正文"（不给就用 N398 那条样例）
 *   cmd=clear  清掉注入的票 / 动态状态 / 已渲染的通知
 *   cmd=dump   把当前行程与融合状态打到 logcat（tag=Fixture）
 */
class FixtureReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        TripStore.init(ctx)
        try {
            when (intent.getStringExtra("cmd") ?: "phase") {
                "phase" -> phase(ctx, intent)
                "trip" -> {
                    clearFixtures(ctx)
                    val trip = buildTrip(intent)
                    inject(ctx, trip)
                }
                "live" -> live(ctx, intent)
                "sms" -> sms(ctx, intent)
                "clear" -> clearFixtures(ctx)
                "dump" -> dump(ctx)
                "tree" -> tree(ctx)
                else -> Log.w(TAG, "未知 cmd")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "注入失败: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    // ---------- 阶段预设 ----------

    /**
     * 相对当前的分钟偏移：dep = 发车, arr = 到达。
     *
     * 期望结果（火车）：
     *   before   dep+95  → 待发车（窗口内但未进入候车档）        蓝 #2C6BF2? 否，UPCOMING 橙
     *   waiting  dep+25  → 候车中（发车前 30 分钟档）            蓝
     *   checking dep+12  → 正在检票（发车前 20 分钟档）          绿
     *   running  dep-60  → 运行中 · xx 到达，进度约 35%          墨灰
     *   nearing  dep-102 → 即将到站 · 请提前整理行李，进度 9x    红
     *   arrived  arr-6   → 已到站 · 辛苦了，进度 100             浅灰
     *   gone     arr-20  → 已过「到点 +15 分钟」，实况应被撤下   —
     */
    private fun phase(ctx: Context, intent: Intent) {
        val name = intent.getStringExtra("phase") ?: "checking"
        val flight = (intent.getStringExtra("kind") ?: "train").equals("flight", true)
        // depMin/arrMin = 相对现在的分钟数
        val (depMin, arrMin) = when (name) {
            "before" -> 95 to 95 + 270
            "waiting" -> 25 to 25 + 270
            "checking" -> 12 to 12 + 270
            "running" -> -60 to 110
            "nearing" -> -102 to 3
            "arrived" -> -100 to -6
            "gone" -> -100 to -20
            // 航班专用
            "checkin" -> 90 to 90 + 150
            "boarding" -> 30 to 30 + 150
            "takeoff" -> -30 to 90
            "landing" -> -150 to 3
            "landed" -> -150 to -6
            else -> {
                Log.w(TAG, "未知 phase=$name，回落到 checking")
                12 to 12 + 270
            }
        }
        val now = System.currentTimeMillis()
        clearFixtures(ctx)
        val trip = Trip(
            eventId = -(now / 1000),
            trainNo = if (flight) "CA1234" else "G9999",
            fromStation = if (flight) "北京首都" else "北京北",
            toStation = if (flight) "上海虹桥" else "包头",
            departAt = now + depMin * 60_000L,
            arriveAt = now + arrMin * 60_000L,
            seat = if (flight) "32A" else "03车06B号",
            gate = if (flight) "C21" else "3",
            rawTitle = "fixture:$name",
            kind = if (flight) TripKind.FLIGHT else TripKind.TRAIN,
        )
        Log.i(
            TAG,
            "注入阶段 $name (${if (flight) "flight" else "train"}): " +
                "${trip.trainNo} ${hhmm(trip.departAt)} → ${hhmm(trip.arriveAt)}",
        )
        inject(ctx, trip)
    }

    private fun buildTrip(intent: Intent): Trip {
        val now = System.currentTimeMillis()
        val dep = intent.getLongExtra("dep", 0L).takeIf { it > 0 }
            ?: (now + intent.getLongExtra("depIn", 10L) * 60_000L)
        // noArr=1 → 到达时刻设为 0，模拟「票面和时刻表都拿不到到达时间」
        val arr = if (intent.getStringExtra("noArr") == "1") {
            0L
        } else {
            intent.getLongExtra("arr", 0L).takeIf { it > 0 }
                ?: (now + intent.getLongExtra("arrIn", 190L) * 60_000L)
        }
        val no = intent.getStringExtra("no") ?: "G9999"
        val flight = intent.getStringExtra("kind")?.equals("flight", true) == true ||
            Regex("""^[A-Z]{2}[0-9]{2,4}$""").matches(no)
        return Trip(
            eventId = -(now / 1000),
            trainNo = no,
            fromStation = intent.getStringExtra("from") ?: if (flight) "北京首都" else "北京北",
            toStation = intent.getStringExtra("to") ?: if (flight) "上海虹桥" else "包头",
            departAt = dep,
            arriveAt = arr,
            seat = intent.getStringExtra("seat") ?: if (flight) "32A" else "03车06B号",
            gate = intent.getStringExtra("gate") ?: if (flight) "C21" else "3",
            rawTitle = "fixture:manual",
            kind = if (flight) TripKind.FLIGHT else TripKind.TRAIN,
        )
    }

    // ---------- 动态状态（模拟「开始检票」「晚点 25 分」这类推送） ----------

    /** 短信兜底：把一段短信正文喂给真实的短信通道，验证「通知 → 行程」整条路 */
    private fun sms(ctx: Context, intent: Intent) {
        val text = intent.getStringExtra("text")
            ?: "您购买的从深圳开往东莞东的N398次列车，将于07:30分准时发车[铁路12306]"
        val trip = TripNotificationListener.captureTripFromSms(text, ctx)
        if (trip == null) {
            Log.i(TAG, "短信未成行（缺车次/时间/站名，或场景关着，或这趟已经存过）: ${text.take(40)}")
        } else {
            Log.i(
                TAG,
                "短信成行 ${trip.kind} ${trip.trainNo} ${trip.fromStation}→${trip.toStation} " +
                    "@${hhmm(trip.departAt)} seat=${trip.seat.ifBlank { "-" }}",
            )
        }
    }

    private fun live(ctx: Context, intent: Intent) {
        val no = intent.getStringExtra("no") ?: "G9999"
        val statusName = intent.getStringExtra("status") ?: "CHECKING"
        val status = runCatching { TripStatus.valueOf(statusName.uppercase()) }
            .getOrDefault(TripStatus.CHECKING)
        val state = TripLiveState(
            trainNo = no,
            gate = intent.getStringExtra("gate") ?: "",
            seat = intent.getStringExtra("seat") ?: "",
            delayMinutes = intent.getIntExtra("delay", 0),
            status = status,
            note = intent.getStringExtra("note") ?: "",
            source = "debug",
            updatedAt = System.currentTimeMillis(),
            kind = if (intent.getStringExtra("kind")?.equals("flight", true) == true) {
                TripKind.FLIGHT
            } else {
                TripKind.TRAIN
            },
        )
        TripStore.putLiveState(state)
        Log.i(TAG, "注入动态 ${state.trainNo}: ${state.status.name} gate=${state.gate} delay=${state.delayMinutes}")
        TripMonitorService.start(ctx)
    }

    // ---------- 注入 / 清理 ----------

    private fun inject(ctx: Context, trip: Trip) {
        TripPrefs.addCapturedTrip(trip, ctx)
        // 注入后立刻重排闹钟：窗口内的行程会直接拉起服务
        TripAlarmScheduler.rescheduleAll(ctx)
        TripMonitorService.start(ctx)
    }

    /**
     * 清掉注入物：假票、动态状态、到达时刻覆盖、已渲染通知。
     *
     * 这里直接写 SharedPreferences：TripPrefs 没有「删除某条抓拍行程」的公开
     * 方法（生产代码用不到），为测试去改生产 API 不划算。键名与 TripPrefs 保持一致。
     */
    private fun clearFixtures(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TRIPS)
            .remove(KEY_LIVE)
            .remove(KEY_ARRIVE_AUTO)
            .apply()
        // 内存里的单例也要压住。
        // 这里必须写 updatedAt = now 而不是 0：TripStore.putLiveState 的判据是
        // `state.updatedAt >= old.updatedAt`，写 0 永远不成立，旧状态（比如上一轮
        // 注入的晚点 60 分）会一直留着，后面所有阶段都被它污染。
        // status 用 UPCOMING，时间推断会覆盖它，不留副作用。
        val now = System.currentTimeMillis()
        listOf("G9999", "CA1234").forEach {
            TripStore.putLiveState(
                TripLiveState(
                    trainNo = it,
                    status = TripStatus.UPCOMING,
                    updatedAt = now,
                    source = "debug",
                ),
            )
        }
        runCatching { LiveCapsule(ctx).cancel() }
        runCatching { ctx.stopService(Intent(ctx, TripMonitorService::class.java)) }
        Log.i(TAG, "已清理注入数据")
    }

    private fun dump(ctx: Context) {
        val trips = TripPrefs.loadCapturedTrips(ctx)
        Log.i(TAG, "抓拍行程 ${trips.size} 条")
        trips.forEach { t ->
            val m = TripStore.merge(t)
            Log.i(
                TAG,
                "  ${t.trainNo} ${t.kind} dep=${hhmm(t.departAt)} arr=${hhmm(t.arriveAt)} " +
                    "seat=${t.seat} gate=${t.gate} → 状态=${m.status.name} 来源=${m.fromSource} " +
                    "delay=${m.delayMinutes} active=${t.isActive()}",
            )
        }
    }

    /** 把识屏服务此刻看到的节点树打到 logcat（tag=Tree），用来查 WebView/自绘页面读不到的原因 */
    private fun tree(ctx: Context) {
        val svc = ScreenReaderService.instance
        if (svc == null) {
            Log.w(TAG, "tree：识屏服务未连接")
            return
        }
        val text = ScreenReaderService.lastText
        Log.i(TREE_TAG, "=== lastText (${text.length} chars) ===")
        var i = 0
        while (i < text.length) {
            val end = minOf(i + 3000, text.length)
            Log.i(TREE_TAG, text.substring(i, end))
            i = end
        }
        Log.i(TREE_TAG, "=== lastText end ===")
        val tree = svc.dumpActiveTree()
        Log.i(TREE_TAG, "=== tree (${tree.length} chars) ===")
        // logcat 单条有长度上限，切成 3000 字一段
        i = 0
        while (i < tree.length) {
            val end = minOf(i + 3000, tree.length)
            Log.i(TREE_TAG, tree.substring(i, end))
            i = end
        }
        Log.i(TREE_TAG, "=== tree end ===")
    }

    private fun hhmm(ts: Long): String =
        if (ts <= 0L) "—" else DateFormat.format("MM-dd HH:mm", ts).toString()

    companion object {
        private const val TAG = "Fixture"
        private const val TREE_TAG = "Tree"
        private const val PREFS = "trainlive_prefs"
        private const val KEY_TRIPS = "captured_trips"
        private const val KEY_LIVE = "live_states"
        private const val KEY_ARRIVE_AUTO = "arrive_auto"
    }
}
