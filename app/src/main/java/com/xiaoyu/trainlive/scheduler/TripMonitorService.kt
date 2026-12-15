package com.xiaoyu.trainlive.scheduler

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import android.text.format.DateFormat
import android.util.Log
import androidx.core.content.getSystemService
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.data.CalendarRepository
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStatus
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.notification.LiveCard
import com.xiaoyu.trainlive.notification.LiveCapsule
import com.xiaoyu.trainlive.net.TrainSchedule
import com.xiaoyu.trainlive.widget.TripWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * 限时前台服务：只在「行程展示窗口」内运行。
 *
 * 由精确闹钟唤醒（TripAlarmScheduler），窗口内每 10 秒检测一次状态变化；
 * 只有关键节点（检票/发车/晚点等）变化才 notify 刷新胶囊，平时静止常驻。
 * 一旦没有活跃行程（到站或全部结束），立即 stopSelf() + 释放 WakeLock。
 */
class TripMonitorService : Service() {

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.IO + job)
    private lateinit var capsule: LiveCapsule
    private lateinit var repo: CalendarRepository
    private var wakeLock: PowerManager.WakeLock? = null
    private var idleTicks = 0
    /** 正在查时刻表的行程（车次@发车），避免每个 tick 重复发请求 */
    private val fetchRequested = mutableSetOf<String>()
    /** 12306 查询失败的行程与时间：失败后 10 分钟内不再重试，避免每轮都打网络 */
    private val arrivalFailAt = mutableMapOf<String, Long>()
    /** 刷新循环只允许起一个：闹钟、MainActivity、日历变化都会 startService，重复起会叠出多个 10s 循环 */
    private var loopStarted = false

    /** 唤醒信号：演示页切阶段时用它跳过 10 秒的等待 */
    private val wakeUp = kotlinx.coroutines.channels.Channel<Unit>(
        kotlinx.coroutines.channels.Channel.CONFLATED,
    )

    companion object {
        private const val TAG = "TripMonitor"

        /** 立刻刷一拍（演示页专用） */
        private const val ACTION_REFRESH = "com.xiaoyu.trainlive.action.REFRESH"
        private const val TICK_MS = 10_000L
        private const val MAX_IDLE_TICKS = 6 // 连续 6 次（1 分钟）无行程就自停，容错闹钟抖动
        /** 连续 3 次（30 秒）都查不到行程才撤胶囊，避免 provider 抖动导致实况闪断 */
        private const val CANCEL_AFTER_EMPTY_TICKS = 3
        /**
         * 到点后多久认定「已到站」。
         *
         * 票面时刻是计划值，留 5 分钟给正常误差：17:03 到，17:03~17:08
         * 之间卡片显示「已到站」但仍算宽限，之后才真正收摊。
         */
        private const val CLOCK_DONE_MS = 5 * 60_000L
        /**
         * 认定到站后再挂多久收尾，随后撤胶囊并退出服务。
         *
         * 与 [Trip.TAIL_AFTER_ARRIVE_MS]（到点 +15 分钟）对齐：
         * 17:03 到站 → 17:08 显示「已到站」→ 17:18 实况消失。
         * 窗口结束时闹钟重排不会再把这趟车排进来，避免「停了又被拉起」的空转。
         */
        private const val DONE_TAIL_MS = 10 * 60_000L
        /** 时刻表查询失败后的重试间隔 */
        private const val ARRIVAL_RETRY_MS = 10 * 60_000L

        /**
         * 「即将到站」的强调色（红）。
         *
         * 不借用 [TripStatus] 里的枚举值：DELAYED 也是红，但语义是「晚点」，
         * 混用会让日志和状态判断变得含混。这里就是一个纯视觉常量。
         */
        private const val NEARING_RED = "#FF4D4F"

        /** 航班号特征：两位航司代码开头（CA1234 / MU5678） */
        private val FLIGHT_NO = Regex("""^[A-Z]{2}[0-9]""")

        fun start(context: Context) {
            val intent = Intent(context, TripMonitorService::class.java)
            context.startForegroundService(intent)
        }

        /**
         * 让服务立刻重算一次。
         *
         * 演示页切「运行中 → 已到站」时，如果只调 [start]，服务已经在跑，
         * onStartCommand 会直接忽略，得等循环里那 10 秒的 delay 才更新 ——
         * 点了按钮半天没反应，看着像坏了。
         */
        fun refresh(context: Context) {
            runCatching {
                val intent = Intent(context, TripMonitorService::class.java)
                    .setAction(ACTION_REFRESH)
                context.startForegroundService(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        TripStore.init(applicationContext)
        capsule = LiveCapsule(this)
        repo = CalendarRepository(this)
        // 前台服务必须有一条通知，这里直接借用实况的通知位（3001）：
        // 卡片还没出来时挂静音占位版，[LiveCapsule.show] 之后用同一个 id
        // 覆盖成实况卡，通知栏始终只有一条。
        startForeground(LiveCapsule.NOTIFICATION_ID, capsule.quiet())
        acquireWakeLock()
        Log.d(TAG, "限时服务启动（窗口内刷新，结束自停）")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 演示页切阶段时不用等下一拍（10 秒）：直接捅醒循环
        if (intent?.action == ACTION_REFRESH) {
            wakeUp.trySend(Unit)
            return START_STICKY
        }
        if (loopStarted) {
            Log.d(TAG, "服务已在运行，忽略重复启动")
            return START_STICKY
        }
        loopStarted = true
        scope.launch {
            while (isActive) {
                try {
                    val keepRunning = tick()
                    if (!keepRunning) {
                        idleTicks++
                        if (idleTicks == CANCEL_AFTER_EMPTY_TICKS) {
                            Log.d(TAG, "连续 $idleTicks 次查不到行程，撤下实况")
                            capsule.cancel()
                            // 实况撤了，负一屏也得跟着撤。
                            // 只靠「服务 push 快照」是不够的：行程窗口一结束，
                            // findActiveTrip() 返回 null，服务直接走空闲分支，根本
                            // 不会经过 shouldCancel，于是负一屏上留着一张已到站的票，
                            // 一直到快照 30 分钟过期才消失（真机复现过）。
                            TripWidgetProvider.clear(this@TripMonitorService)
                        }
                        if (idleTicks >= MAX_IDLE_TICKS) {
                            Log.d(TAG, "连续 $idleTicks 次无活跃行程，停止服务并释放 WakeLock")
                            capsule.cancel()
                            TripWidgetProvider.clear(this@TripMonitorService)
                            TripAlarmScheduler.rescheduleAll(applicationContext)
                            stopSelf()
                            return@launch
                        }
                    } else {
                        idleTicks = 0
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "扫描异常: ${e.message}")
                }
                // 平时 10 秒一拍；收到 refresh 时立刻进入下一拍
                withTimeoutOrNull(TICK_MS) { wakeUp.receive() }
            }
        }
        return START_STICKY
    }

    /**
     * 单次扫描 + 刷新。
     * @return true 表示存在活跃行程（需继续轮询），false 表示当前无行程
     */
    private fun tick(): Boolean {
        // WakeLock 只租 10 分钟，长途行程中途会过期 —— 每轮续上，否则深度睡眠下
        // 服务容易被系统冻结，实况就「莫名其妙消失一段时间」
        if (wakeLock?.isHeld != true) acquireWakeLock()

        // 没有日历权限就没什么可看的 —— 但演示行程是例外：它不走日历，
        // 用户点「预览效果」时往往还没授权，不能因为没授权就什么都不发生。
        val demoPresent = TripPrefs.loadCapturedTrips(this).any { it.eventId < 0 }
        if (!demoPresent && checkSelfPermission(android.Manifest.permission.READ_CALENDAR)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "无 READ_CALENDAR 权限，跳过")
            return false
        }

        TripStore.cleanExpired()
        val trip = findActiveTrip()
        if (trip == null) {
            // 不在这里立即撤胶囊：日历 provider 偶发返回空、场景开关瞬时读失败都会
            // 造成一次空窗。交给外层「连续 N 次都空」再撤，避免实况闪断。
            Log.d(TAG, "本轮未找到活跃行程")
            return false
        }

        // 到达时刻还缺（日历里只有 1 小时占位）：后台去 12306 时刻表查一次
        ensureArrival(trip)

        val merged = TripStore.merge(trip)
        val card = buildCard(trip, merged)

        // 结束判定。
        //
        // 以前只认「动态确认到站」，时间推断的到站一律不撤，靠窗口末端
        // arriveAt + 90 分钟兜底 —— 于是 17:03 到站，17:14 卡片还挂着。
        // 现在两条都算：识屏/通知说到了，或者计划到达时刻过去 5 分钟（容忍晚点）。
        // 认定之后挂 10 分钟收尾，然后撤卡片、退出服务。
        val now = System.currentTimeMillis()
        val arriveEff = effectiveArrive(trip, merged)
        val dynamicDone = merged.status.isFinished && merged.fromSource != "time"
        // 没有可用到达时刻时，交给 Trip.tailMs()（6 小时）兜底，
        // 而不是这里再写死一个数：以前是 2 小时，跨省车次会人还在车上就撤卡。
        val doneAt = if (arriveEff > 0) arriveEff + CLOCK_DONE_MS
                     else trip.departAt + trip.tailMs()
        val done = dynamicDone || now >= doneAt
        // 航旅纵横抓拍的新航班可能没有到达时刻（arriveAt=0）：此时已落地/已取消
        // 由动态状态直接确认，不必再等 departAt + 6 小时的窗口兜底
        val shouldCancel = merged.status == TripStatus.CANCELLED ||
            (done && (now >= doneAt + DONE_TAIL_MS || (dynamicDone && arriveEff <= 0)))

        capsule.show(card, shouldCancel)
        if (shouldCancel) {
            // 负一屏/桌面小组件跟着撤：到站了还留着一张票，比没有更糟
            TripWidgetProvider.clear(this)
            // 立刻退出：不再等外层 idle 计数，避免「已到站」之后还继续轮询
            Log.d(TAG, "行程已结束，撤下实况并停止服务")
            return false
        }
        // 同一份卡片快照推给小组件，保证负一屏与通知栏永远说的是同一件事
        TripWidgetProvider.push(this, card)
        Log.d(
            TAG,
            "刷新胶囊: ${card.trainNo} [${card.statusLabel}] seat=${card.seat} gate=${card.gate} " +
                "time=${card.timeText} arrived=${card.arriveTimeText} " +
                "progress=${card.progress} src=${merged.fromSource}",
        )
        return true
    }

    /**
     * 有效到达时刻：计划到达 + 晚点分钟数。
     *
     * 列车晚点 30 分钟时，计划时刻早就过了，直接按计划判「已到站」会把
     * 还在车上的人当成下车了 —— 所以晚点信息优先。
     *
     * @return 0 表示没有可信的到达时刻
     */
    private fun effectiveArrive(trip: Trip, merged: TripStore.MergedTrip): Long {
        if (trip.arriveAt <= trip.departAt) return 0L
        val delay = merged.delayMinutes.coerceIn(0, 600)
        return trip.arriveAt + delay * 60_000L
    }

    /**
     * 找到当前应该展示的行程。
     *
     * 关键：同一车次的「日历那份」和「识屏抓拍那份」要**合并成一个**，不能再谁先命中用谁。
     * 以前日历那份到站后（arriveAt+30min 窗口结束）会失效，抓拍那份因为没有到达时间
     * 还会继续 active 三小时，于是卡片「消失半小时又冒出来」，且字段被残缺数据覆盖
     * （站名变成「出发地/到达地」、座位从「03车06B号」变成「06B」）。
     */
    private fun findActiveTrip(): Trip? {
        val now = System.currentTimeMillis()
        val calendarTrips = if (checkSelfPermission(android.Manifest.permission.READ_CALENDAR)
            == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { repo.loadUpcomingTrips() }
                .getOrDefault(emptyList())
                // 日历里的行程也要过开关：关掉「电影演出」后，日历票不该还弹出来。
                // 演示行程（eventId<0）走下面 captured 那条，不受此限制。
                .filter { SceneSwitch.isEnabled(it.kind, this) }
        } else {
            emptyList()
        }
        val captured = TripPrefs.loadCapturedTrips(this)
            // 演示行程（eventId < 0）不受场景开关限制：用户点「预览效果」就是想看，
            // 哪怕他把「火车票」开关关着，也不该点完什么都没发生
            .filter { it.eventId < 0 || SceneSwitch.isEnabled(it.kind, this) }

        // 演示行程必须**单独拎出来**，不能参与下面的「日历 + 抓拍」合并：
        // 演示用的车次 G2483 和用户日历里那趟真 G2483 同名，一合并演示的
        // 发车/到达时刻就被日历那份盖掉，结果是「今天 13:02 的车」—— 早就结束了，
        // 于是点完按钮什么也不显示。
        val demos = captured.filter { it.eventId < 0 }
        val realCaptured = captured.filter { it.eventId >= 0 }

        val merged = calendarTrips.map { base ->
            foldCaptured(base, realCaptured.filter { it.trainNo.equals(base.trainNo, ignoreCase = true) })
        }
        val capturedOnly = realCaptured.filter { c ->
            merged.none { it.trainNo.equals(c.trainNo, ignoreCase = true) }
        }
        // 12306 时刻表查到的计划到达时刻覆盖日历里的 1 小时占位（如果有）
        return (demos + merged + capturedOnly)
            .map { TripStore.withOverride(it) }
            .firstOrNull { it.isActive(now) }
    }

    /** 日历行程为主数据，抓拍数据只用来补空缺字段 */
    private fun foldCaptured(base: Trip, others: List<Trip>): Trip {
        if (others.isEmpty()) return base
        var seat = base.seat
        var gate = base.gate
        var arrive = base.arriveAt
        var from = base.fromStation
        var to = base.toStation
        others.forEach { o ->
            seat = TripStore.richerText(seat, o.seat)
            if (gate.isBlank()) gate = o.gate
            if (arrive <= 0L) arrive = o.arriveAt
            if (from.isBlank()) from = o.fromStation
            if (to.isBlank()) to = o.toStation
        }
        return base.copy(seat = seat, gate = gate, arriveAt = arrive, fromStation = from, toStation = to)
    }

    private fun isFlight(trip: Trip): Boolean =
        FLIGHT_NO.matches(trip.trainNo) || trip.kind == TripKind.FLIGHT

    /**
     * 用 12306 官方时刻表校正「计划到达时刻」（只查火车）。
     *
     * 以前只在**日历里没有到达时间**时才查，于是遇到两种情况都会显示错值：
     *  - 12306 会随车次动态更新日历事件，把结束时间改成「预计到达」（比如 17:10），
     *    我们读到 17:10 就以为已经有时刻，永远不去核对计划到达（17:03）；
     *  - 日历里那个「1 小时占位」偶尔不是整一小时，也不会被识别成占位。
     *
     * 现在改成：只要这趟车还没查过 12306，就查一次，并以时刻表为准覆盖日历值。
     * 查到的值写进 TripPrefs.arrive_auto，
     * 之后 [TripStore.withOverride] 会一直贴在行程上，闹钟窗口、收尾时间、
     * 「即将到站」判断全部跟着变准。
     */
    private fun ensureArrival(trip: Trip) {
        if (trip.kind != TripKind.TRAIN || trip.departAt <= 0L) return
        // 演示行程自带到达时刻，不能拿去查 12306：查回来的是这趟车**今天**的
        // 真实时刻（比如 17:03），会把演示的 23:21 盖掉，卡片上就变成「还有 19 小时」
        if (trip.eventId < 0) return
        // arrive_auto 只有本方法会写，有值即「这趟车已经核对过计划时刻」
        if (TripPrefs.getArriveAuto(trip, this) > 0L) return
        val key = "${trip.trainNo}@${trip.departAt}"
        val now = System.currentTimeMillis()
        if (now - (arrivalFailAt[key] ?: 0L) < ARRIVAL_RETRY_MS) return
        synchronized(fetchRequested) {
            if (!fetchRequested.add(key)) return
        }
        scope.launch {
            val t = withContext(Dispatchers.IO) {
                TrainSchedule.lookupArrival(
                    this@TripMonitorService,
                    trip.trainNo,
                    trip.toStation,
                    trip.departAt,
                )
            }
            if (t > 0L) {
                TripPrefs.setArriveAuto(trip, t, this@TripMonitorService)
                arrivalFailAt.remove(key)
                Log.d(TAG, "核对到达时刻：${trip.trainNo} ${trip.toStation} ${hhmm(t)}")
                TripAlarmScheduler.rescheduleAll(this@TripMonitorService)
                tick() // 立刻按真实到达时刻重画一次（含进度条与剩余时间）
            } else {
                synchronized(fetchRequested) { fetchRequested.remove(key) }
                arrivalFailAt[key] = System.currentTimeMillis()
            }
        }
    }

    /** 把一趟行程 + 融合状态，装成卡片快照 */
    private fun buildCard(trip: Trip, merged: TripStore.MergedTrip): LiveCard {
        val flight = isFlight(trip)
        val route = if (trip.fromStation.isNotBlank() && trip.toStation.isNotBlank()) {
            "${trip.fromStation} → ${trip.toStation}"
        } else {
            ""
        }
        val now = System.currentTimeMillis()
        val arriveEff = effectiveArrive(trip, merged)

        // 电影/演出有自己一套措辞：没有检票口、没有到达站的动词，
        // 状态是「待开场 / 观影中 / 即将散场 / 已散场」。进度与收尾时间
        // 仍走同一条链路（散场 +5 分钟认结束、+15 分钟撤卡片）。
        if (trip.kind == TripKind.SHOW) return buildShowCard(trip, merged, now)

        // 到达前 5 分钟起算「即将到站」：这段时间人还在车上，显示「已发车·途中」
        // 会让人觉得状态没跟上，但也不能直接判「已到站」。
        // 上界到「到点 + 5 分钟」为止 —— 以前给到 +30 分钟，于是 17:14 还在「即将到站」。
        //
        // 必须同时认 DEPARTED（火车）和 TAKEOFF（航班）：之前只判了 DEPARTED，
        // 而航班推断出来的是 TAKEOFF，于是「即将降落」这个分支永远走不到 ——
        // 真机上距落地 3 分钟，标签还停在灰色的「飞行中」，落地后直接跳「已到达」。
        val inTransit = merged.status == TripStatus.DEPARTED || merged.status == TripStatus.TAKEOFF
        val nearing = inTransit && arriveEff > 0 &&
            now >= arriveEff - 5 * 60_000L &&
            now < arriveEff + CLOCK_DONE_MS
        // 过了到点（+5 分钟容差）就认「已到站」，卡片收尾阶段也要说人话
        val done = arriveEff > 0 && now >= arriveEff + CLOCK_DONE_MS

        // 即将到站用红色强调：这是全程唯一需要「抬眼看一眼」的节点。
        // 以前颜色跟着 DEPARTED 走（墨灰），状态字变了颜色没变，看起来像没反应。
        val cardColor = when {
            done -> TripStatus.ARRIVED.color
            nearing -> NEARING_RED
            else -> merged.status.color
        }

        return LiveCard(
            trainNo = trip.trainNo,
            route = route,
            seat = merged.seat.ifBlank { trip.seat },
            gate = merged.gate.ifBlank { trip.gate },
            gateLabel = if (flight) "登机口" else "检票口",
            statusLabel = when {
                done -> if (flight) "已落地 · 欢迎抵达" else "已到站 · 辛苦了"
                nearing -> if (flight) "即将降落 · 请系好安全带" else "即将到站 · 请提前整理行李"
                else -> statusLabel(trip, merged.status, merged.delayMinutes, merged.note)
            },
            statusShort = when {
                done -> if (flight) "已落地" else "已到站"
                nearing -> if (flight) "即将降落" else "即将到站"
                else -> statusShort(merged.status, merged.delayMinutes, flight)
            },
            timeText = hhmm(trip.departAt),
            statusColor = cardColor,
            isFlight = flight,
            fromStation = trip.fromStation,
            toStation = trip.toStation,
            // 到达时间解析不到时显示「—」：日历事件常被写成 1 小时占位，
            // 与其显示一个错的时刻（13:02 发车却写 14:02 到），不如明确表示未知。
            //
            // 这里必须用 arriveEff（计划 + 晚点）而不是 trip.arriveAt：
            // 之前卡片上的到达时刻写计划值，而状态判定和轨道进度用含晚点的时间，
            // 同一张卡上出现两套时间基准 —— 晚点 30 分时卡片写「19:16 到达」、
            // 状态却是「运行中」，用户看着到点时间过了卡还没动静。
            arriveTimeText = when {
                arriveEff > 0 -> hhmm(arriveEff)
                // 到达时刻早于发车 = 数据不可用（日历 1 小时占位没解析出结果），
                // 显示一个过去的时刻比显示「—」更容易误导
                trip.arriveAt > trip.departAt -> hhmm(trip.arriveAt)
                else -> "—"
            },
            progress = progressOf(trip, merged.status, arriveEff, done, now),
            trailing = if (done) "" else trailingText(trip, merged, arriveEff, now),
            boardingTime = merged.boardingTime,
            counter = merged.counter,
            baggage = merged.baggage,
            // 场景必须显式带上：cards 的默认 scene 是 TRAIN，早先航班漏传后
            // 落地卡画成了火车图标、到达动词也写成「到达」而不是「落地」。
            scene = if (flight) TripKind.FLIGHT else TripKind.TRAIN,
        )
    }

    /** 电影 / 演出的卡片：把车票那套「检票口 / 到站」换成「影厅 / 散场」 */
    private fun buildShowCard(trip: Trip, merged: TripStore.MergedTrip, now: Long): LiveCard {
        val start = trip.departAt
        val end = trip.arriveAt
        val hasEnd = end > start
        val progress = when {
            hasEnd && now >= end -> 100
            hasEnd && now > start ->
                (((now - start).toFloat() / (end - start)) * 100).toInt().coerceIn(2, 99)
            now > start -> 50
            else -> 0
        }
        val done = hasEnd && now >= end
        val ending = hasEnd && now >= end - 10 * 60_000L && !done
        val seat = merged.seat.ifBlank { trip.seat }
        val hall = merged.gate.ifBlank { trip.gate }

        return LiveCard(
            trainNo = trip.trainNo.ifBlank { "电影演出" },
            route = "${trip.fromStation} → ${trip.toStation}",
            seat = seat.ifBlank { "座位待确认" },
            gate = hall,
            gateLabel = "影厅",
            statusLabel = when {
                done -> "已散场 · 辛苦了"
                ending -> "即将散场 · 请整理好随身物品"
                now < start -> "即将开场 · 请提前入场"
                else -> if (hasEnd) "观影中 · ${hhmm(end)} 散场" else "观影中"
            },
            statusShort = when {
                done -> "已散场"
                ending -> "即将散场"
                now < start -> "待开场"
                else -> "观影中"
            },
            timeText = hhmm(start),
            statusColor = when {
                done -> TripStatus.ARRIVED.color
                ending -> NEARING_RED
                now < start -> TripStatus.UPCOMING.color
                else -> TripStatus.DEPARTED.color
            },
            fromStation = trip.fromStation.ifBlank { "影院" },
            toStation = trip.toStation.ifBlank { "散场" },
            arriveTimeText = if (hasEnd) hhmm(end) else "—",
            progress = progress,
            trailing = when {
                done -> ""
                now < start -> if (hall.isNotBlank()) "影厅 $hall" else ""
                hasEnd -> {
                    val minutes = ((end - now) / 60_000L).toInt().coerceAtLeast(1)
                    "距散场 $minutes 分钟"
                }
                else -> ""
            },
            scene = TripKind.SHOW,
        )
    }

    /**
     * 座位行右侧文案。
     *
     * 未发车：检票口（此刻唯一想知道的是去哪个口）。
     * 上车后：检票口已无用，换成真实剩余时长。
     *
     * 以前是「不足一小时就写还有半小时、半小时内留空」，两处都不对：
     * 剩 58 分钟和剩 31 分钟都写「半小时」，是假的；而清空的那一刻
     * 签名变化会触发一次刷新，弹出通知却什么信息都没有。
     *
     * 现在全程都有数，粒度按「就近」取整：一小时以上 15 分钟一档，
     * 一小时内 5 分钟一档，误差都在一档之内；五分钟内按真实分钟数报
     * （「还有 3 分钟」），既不留空也不虚报。
     */
    private fun trailingText(
        trip: Trip,
        merged: TripStore.MergedTrip,
        arriveEff: Long,
        now: Long,
    ): String {
        val departed = now >= trip.departAt
        if (!departed) {
            return if (merged.gate.isBlank()) "" else "${if (isFlight(trip)) "登机口" else "检票口"} ${merged.gate}"
        }
        if (merged.status.isFinished) return ""
        // 用 arriveEff（含晚点）而不是计划的 trip.arriveAt：否则晚点 30 分时
        // 卡片会把「还有 1 小时 15 分」写死成计划值，到点也清不干净。
        if (arriveEff <= 0 || arriveEff <= trip.departAt) return ""
        val left = arriveEff - now
        if (left <= 0) return ""
        val minutes = (left / 60_000L).toInt()
        // 五分钟内按真实分钟报数，不要留空。
        // 留空的那一刻右上角会空出一块，看起来像渲染缺了一块；而状态行已经是
        // 「即将到站」，这里补一句确切分钟数正好。
        // 不足一分钟时向上取成 1，避免出现「还有 0 分钟」。
        if (minutes <= 5) return "还有 ${minutes.coerceAtLeast(1)} 分钟"
        val step = if (minutes >= 60) 15 else 5
        // 一小时内先就近到 5 分钟，但别让 58 分被就近成「1 小时」
        val q = if (minutes < 60) {
            minOf(((minutes + step / 2) / step) * step, 55)
        } else {
            ((minutes + step / 2) / step) * step
        }
        val remain = when {
            q < 60 -> "还有 $q 分钟"
            q % 60 == 0 -> "还有 ${q / 60} 小时"
            else -> "还有 ${q / 60} 小时 ${q % 60} 分"
        }
        // 晚点信息在发车后没有别的地方承载（状态标签已经推成「运行中」），
        // 挂在剩余时长前面，让人知道这个「还有多久」是已经算过晚点的。
        val delay = merged.delayMinutes
        return if (delay > 0) "晚点 $delay 分 · $remain" else remain
    }

    /**
     * 行程进度：有到达时刻就按时间线性推算，到站直接 100。
     *
     * 以前「即将到站」这一档写死 92，而它横跨「到点前 5 分钟 ~ 到点后 30 分钟」，
     * 于是 17:07 了轨道还差一截、永远填不满 —— 看起来像进度条坏了。
     * 现在不停留在任何写死的档位：时间走到哪就填到哪，到点前最多 99，
     * 认定到站直接 100。
     *
     * 刷新频率由 [LiveCard.signature] 的 `progress / 10` 控制：
     * 一趟 4 小时车程约 10 次静默刷新，不会每个轮询周期都动。
     */
    private fun progressOf(
        trip: Trip,
        status: TripStatus,
        arriveEff: Long,
        done: Boolean,
        now: Long,
    ): Int = when {
        done -> 100
        arriveEff > trip.departAt && now > trip.departAt -> {
            val total = (arriveEff - trip.departAt).toFloat()
            (((now - trip.departAt) / total) * 100f).toInt().coerceIn(2, 99)
        }
        status == TripStatus.DEPARTED || status == TripStatus.TAKEOFF -> 50
        else -> 0
    }

    /** 状态短标签：卡片标题行右侧用，比 statusLabel 更克制 */
    private fun statusShort(status: TripStatus, delayMinutes: Int, flight: Boolean): String =
        when (status) {
            TripStatus.CHECKING -> "正在检票"
            TripStatus.BOARDING -> "正在登机"
            TripStatus.CHECKIN -> "值机中"
            TripStatus.SECURITY -> "已过安检"
            TripStatus.DEPARTED -> "运行中"
            TripStatus.TAKEOFF -> "飞行中"
            TripStatus.ARRIVED -> if (flight) "已落地" else "已到站"
            TripStatus.LANDED -> "已落地"
            TripStatus.BAGGAGE -> "提取行李"
            TripStatus.CANCELLED -> "已取消"
            TripStatus.DELAYED -> if (delayMinutes > 0) "晚点${delayMinutes}分" else "延误"
            TripStatus.WAITING -> if (flight) "候机中" else "候车中"
            TripStatus.UPCOMING -> if (flight) "待起飞" else "待发车"
        }

    /** 状态短标签：只在关键节点变化，驱动卡片颜色与文案 */
    private fun statusLabel(
        trip: Trip,
        status: TripStatus,
        delayMinutes: Int,
        note: String,
    ): String {
        val flight = isFlight(trip)
        val base = when (status) {
            TripStatus.CHECKING -> "正在检票 · 尽快进站"
            TripStatus.BOARDING -> "正在登机 · 前往登机口"
            TripStatus.CHECKIN -> "值机中 · 请提前办理"
            TripStatus.SECURITY -> "已过安检 · 前往登机口"
            // 上车之后唯一关心的是「几点到」，状态文案直接带上到达时刻
            TripStatus.DEPARTED -> if (trip.arriveAt > trip.departAt) {
                "运行中 · ${hhmm(trip.arriveAt)} 到达"
            } else {
                "已发车 · 途中"
            }
            TripStatus.TAKEOFF -> if (trip.arriveAt > trip.departAt) {
                "飞行中 · ${hhmm(trip.arriveAt)} 降落"
            } else {
                "已起飞 · 途中"
            }
            TripStatus.ARRIVED -> if (flight) "已落地" else "已到站"
            TripStatus.LANDED -> "已落地"
            TripStatus.BAGGAGE -> "行李转盘提取"
            TripStatus.CANCELLED -> if (flight) "航班已取消" else "列车已停运"
            TripStatus.DELAYED -> if (delayMinutes > 0) "晚点约${delayMinutes}分" else "行程延误"
            TripStatus.WAITING -> if (flight) "候机中" else "候车中"
            TripStatus.UPCOMING -> if (flight) "待起飞" else "待发车"
        }
        // 附加信息（如「预计14:30发车」）不重复时拼接
        return if (note.isNotBlank() && !base.contains(note)) "$base · $note" else base
    }

    /**
     * 时间格式化 —— 必须按本地时区。
     * 之前用 `(ts / 3_600_000) % 24` 直接算，得到的是 UTC 小时，
     * 导致 13:02 显示成 05:02（差 8 小时）。改用 DateFormat 走系统时区。
     */
    private fun hhmm(ts: Long): String =
        DateFormat.format("HH:mm", ts).toString()

    private fun acquireWakeLock() {
        val pm = getSystemService<PowerManager>()
        wakeLock = pm?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TrainLive::WindowWakeLock",
        )?.apply { acquire(10 * 60 * 1000L) } // 窗口最长 10 分钟持有，超时自动释放兜底
    }

    private fun nm(): NotificationManager = getSystemService<NotificationManager>()!!

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        job.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        capsule.remove()
        Log.d(TAG, "服务销毁，WakeLock 已释放")
        super.onDestroy()
    }
}
