package com.xiaoyu.trainlive.data

import android.util.Log

/**
 * 行程融合中枢（进程内单例）。
 *
 * 三路数据在这里汇合：
 *  1. 日历 Trip（静态：车次、发到时间、座位）—— 由 [CalendarRepository] 查询
 *  2. 读屏 TripLiveState（动态：检票口、晚点、状态）—— 由 ScreenReaderService 写入
 *  3. 通知 TripLiveState（动态：开始检票、晚点推送）—— 由 TripNotificationListener 写入
 *
 * 融合规则：按车次号关联，动态状态若新鲜（10 分钟内）则覆盖静态值；过期自动回落。
 */
object TripStore {

    private const val TAG = "TripStore"

    /** 检票口/座位这类票面事实的保留时长：一周（状态本身仍按 10 分钟判新鲜） */
    private const val FACTS_TTL_MS = 7 * 24 * 3600_000L

    /** 车次号 -> 最新动态状态 */
    private val liveStates = mutableMapOf<String, TripLiveState>()
    private val lock = Any()
    private var appContext: android.content.Context? = null

    /** 用 Application context 初始化，并从磁盘恢复上次的动态状态 */
    fun init(context: android.content.Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            val saved = TripPrefs.loadLiveStates(appContext!!)
            synchronized(lock) {
                saved.forEach { liveStates[it.trainNo] = it }
            }
            Log.d(TAG, "从磁盘恢复 ${saved.size} 条动态状态")
            purgeStaleScreenGatesOnce()
        }
    }

    /**
     * v2.4.8 一次性清理：旧版识屏窗口会串到隔壁车次，把别趟的检票口存进动态缓存
     * （如 K6732 被存成 G793 的 12 号口）。只清「识屏来源」的 gate，通知来源不动
     * （通知文本短、绑定明确，不会串台）；状态/晚点/座位等其余字段保留。
     */
    private fun purgeStaleScreenGatesOnce() {
        val ctx = appContext ?: return
        val sp = ctx.getSharedPreferences("trainlive_prefs", android.content.Context.MODE_PRIVATE)
        val key = "screen_gate_purge_done_v248"
        if (sp.getBoolean(key, false)) return
        var cleared = 0
        synchronized(lock) {
            for ((no, st) in liveStates) {
                if (st.source == "screen" && st.gate.isNotBlank()) {
                    liveStates[no] = st.copy(gate = "")
                    cleared++
                }
            }
            if (cleared > 0) TripPrefs.saveLiveStates(liveStates.values, ctx)
        }
        sp.edit().putBoolean(key, true).apply()
        Log.d(TAG, "一次性清理识屏串台 gate $cleared 条")
    }

    /** 读屏/通知写入动态状态（只保留同一车次的最新一条，且新数据必须更新鲜） */
    fun putLiveState(state: TripLiveState) {
        synchronized(lock) {
            val old = liveStates[state.trainNo]
            if (old == null || state.updatedAt >= old.updatedAt) {
                // 检票口/座位是「票面事实」，不是会过期的动态：
                // 后续读屏只读到首页（上面写着「暂无检票口信息」→ gate 为空）时，
                // 不能把先前从订单页抓到的检票口冲掉。
                val merged = state.copy(
                    gate = state.gate.ifBlank { old?.gate.orEmpty() },
                    seat = if (state.seat.isBlank()) old?.seat.orEmpty() else state.seat,
                    boardingTime = state.boardingTime.ifBlank { old?.boardingTime.orEmpty() },
                    counter = state.counter.ifBlank { old?.counter.orEmpty() },
                    baggage = state.baggage.ifBlank { old?.baggage.orEmpty() },
                )
                liveStates[state.trainNo] = merged
                appContext?.let { TripPrefs.saveLiveStates(liveStates.values, it) }
                Log.d(TAG, "保存动态 ${state.trainNo}: ${state.status.label} src=${state.source} gate=${merged.gate}")
            }
        }
    }

    /** 取某趟行程的动态状态（过期返回 null） */
    /** 清掉某趟车的动态状态（演示结束时用，避免残留状态压住真实行程） */
    fun clearLiveState(trainNo: String) {
        synchronized(lock) {
            if (liveStates.remove(trainNo) != null) {
                appContext?.let { TripPrefs.saveLiveStates(liveStates.values, it) }
            }
        }
    }

    fun getLiveState(trainNo: String, now: Long = System.currentTimeMillis()): TripLiveState? =
        synchronized(lock) {
            liveStates[trainNo]?.takeIf { it.isFresh(now) }
        }

    /**
     * 票面事实（检票口/座位）：保留得比「动态状态」久得多。
     *
     * 状态 10 分钟就过期是合理的（检票/发车会推进），但检票口不会因为
     * 10 分钟没读屏就失效 —— 之前两者共用一个 TTL，用户在订单页抓到检票口，
     * 过一阵回到首页，检票口就变回「—」了，看起来像「识别不到」。
     */
    fun getLiveFacts(trainNo: String, now: Long = System.currentTimeMillis()): TripLiveState? =
        synchronized(lock) {
            liveStates[trainNo]?.takeIf { now - it.updatedAt in 0..FACTS_TTL_MS }
        }

    /** 清理过期状态，避免内存堆积（按票面事实的 TTL 保留，状态本身仍按 10 分钟判新鲜） */
    fun cleanExpired(now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val before = liveStates.size
            liveStates.entries.removeIf { now - it.value.updatedAt !in 0..FACTS_TTL_MS }
            if (before != liveStates.size) {
                appContext?.let { TripPrefs.saveLiveStates(liveStates.values, it) }
                Log.d(TAG, "清理过期动态 ${before - liveStates.size} 条")
            }
        }
    }

    /**
     * 贴上修正值：用户手动校正（最高优先） > 12306 时刻表核对 > 日历解析原值。
     *
     * 12306 写进日历的那个「1 小时占位」不可信，核对过官方时刻表的值才准。
     * 用户在首页大卡上手动改过的字段则最优先 —— 自动识别错了就得能人工兜底。
     *
     * 每个字段独立判断：用户只改了座位，就不要把开始/结束时间一起冻住，
     * 日历后续补上正确时刻仍能自动更新。
     */
    fun withOverride(trip: Trip): Trip {
        val ctx = appContext ?: return trip
        var result = trip
        // 12306 自动核对（仅火车会写 arrive_auto）
        val auto = TripPrefs.getArriveAuto(trip, ctx)
        if (auto > 0L) result = result.copy(arriveAt = auto)
        // 用户手动校正：演出名称/四字段 + 航班到达时间
        val edit = TripPrefs.getEdit(trip.eventId, ctx) ?: return result
        if (edit.name.isNotBlank()) result = result.copy(trainNo = edit.name)
        if (edit.departAt > 0L) result = result.copy(departAt = edit.departAt)
        if (edit.arriveAt > 0L) result = result.copy(arriveAt = edit.arriveAt)
        if (edit.seat.isNotBlank()) result = result.copy(seat = edit.seat)
        if (edit.gate.isNotBlank()) result = result.copy(gate = edit.gate)
        return result
    }

    /**
     * 融合结果：静态行程 + 动态状态，得到当前应展示的最终字段。
     */
    data class MergedTrip(
        val trip: Trip,
        val gate: String,
        val seat: String,
        val status: TripStatus,
        val delayMinutes: Int,
        val note: String,
        val fromSource: String,
        val boardingTime: String = "",
        val counter: String = "",
        val baggage: String = "",
    )

    /**
     * 两个值里取「信息更完整」的那个。
     *
     * 识屏常常只抓到半截：日历写的是「03车06B号」，订单页上只有「06B」。
     * 旧规则「动态非空即覆盖」会把它冲成残的（用户看到座位从「03车06B号」
     * 变成「06B」），所以这里改成包含关系优先，再退回长度比较。
     */
    fun richerText(dynamic: String, fallback: String): String {
        val a = dynamic.trim()
        val b = fallback.trim()
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val x = a.replace(" ", "")
        val y = b.replace(" ", "")
        if (x == y) return a
        if (y.contains(x)) return b   // 动态只是静态的片段 → 保留完整的静态值
        if (x.contains(y)) return a
        return if (a.length >= b.length) a else b
    }

    /** 按场景与时间推断基础状态（无动态数据时的兜底） */
    private fun inferStatus(trip: Trip, now: Long): TripStatus {
        // 电影/演出没有「检票口」「登机口」这些状态，别套火车的检票推断，
        // 否则首页会显示「正在检票」。真正的措辞在 LiveCard 构建处按场景给。
        if (trip.kind == TripKind.SHOW) {
            return if (trip.isDeparted(now)) TripStatus.DEPARTED else TripStatus.UPCOMING
        }
        val flight = trip.kind == TripKind.FLIGHT
        // 票面到达时间不可信 —— 晚点是常态，所以时间本身**不判「已到站」**。
        // 真到站/落地由识屏、通知确认（12306 会推）。到点前 5 分钟起，
        // 卡片文案会切到「即将到站」，窗口末端自然收尾，不会中途消失。
        if (trip.isDeparted(now)) return if (flight) TripStatus.TAKEOFF else TripStatus.DEPARTED
        // 进入检票/登机窗口 —— 不依赖识屏也能自动推进，这是「开始检票没提醒」的兜底
        return if (flight) {
            when {
                now >= trip.departAt - 40 * 60_000L -> TripStatus.BOARDING // 起飞前 40 分钟内 → 登机
                now >= trip.departAt - 60 * 60_000L -> TripStatus.WAITING  // 起飞前 60 分钟内 → 候机
                else -> TripStatus.UPCOMING
            }
        } else {
            when {
                // 高铁/动车普遍提前 15~20 分钟开始检票，取 20 分钟作为推断阈值
                now >= trip.departAt - 20 * 60_000L -> TripStatus.CHECKING
                now >= trip.departAt - 30 * 60_000L -> TripStatus.WAITING
                else -> TripStatus.UPCOMING
            }
        }
    }

    /** 状态进度序号：越大越靠后，用于判断「时间推断是否可以推进旧动态状态」 */
    private fun stage(status: TripStatus): Int = when (status) {
        TripStatus.UPCOMING -> 0
        TripStatus.WAITING -> 1
        TripStatus.CHECKING, TripStatus.CHECKIN -> 2
        TripStatus.SECURITY, TripStatus.BOARDING -> 3
        TripStatus.DEPARTED, TripStatus.TAKEOFF -> 4
        TripStatus.ARRIVED, TripStatus.LANDED, TripStatus.BAGGAGE -> 5
        TripStatus.DELAYED, TripStatus.CANCELLED -> -1 // 特殊状态不参与推进比较
    }

    fun merge(trip: Trip, now: Long = System.currentTimeMillis()): MergedTrip {
        val live = getLiveState(trip.trainNo, now)
        // 状态过期了，但检票口/座位还留着：这两项不该跟着 10 分钟的 TTL 一起消失
        val facts = live ?: getLiveFacts(trip.trainNo, now)
        val inferred = inferStatus(trip, now)
        if (live == null) {
            // 无新鲜状态时，按场景 + 时间推断基础状态；检票口/座位仍用留存的票面事实
            return MergedTrip(
                trip = trip,
                // 日历原文已写明检票口时以票面为准：识屏窗口可能把相邻行程的检票口串过来
                // （如 K6732 被串成 G793 的「12号口」），动态只用来补日历没写的空档。
                gate = trip.gate.ifBlank { facts?.gate.orEmpty() },
                seat = facts?.let { richerText(it.seat, trip.seat) } ?: trip.seat,
                status = inferred,
                delayMinutes = 0,
                note = "",
                fromSource = "time",
                boardingTime = facts?.boardingTime.orEmpty(),
                counter = facts?.counter.orEmpty(),
                baggage = facts?.baggage.orEmpty(),
            )
        }
        val flight = trip.kind == TripKind.FLIGHT
        // 动态状态优先，但有两种例外：
        //  a) 晚点：以「预计发车 +10 分钟」为界，超过才推进为已发车，避免晚点时被时间推断抢跑；
        //  b) 旧动态停在「候车中」而时间已进入检票窗口 —— 用时间推断推进，否则永远不弹检票提醒。
        val status = when (live.status) {
            TripStatus.CANCELLED -> TripStatus.CANCELLED
            TripStatus.DELAYED -> {
                // 不知道延误到几点（delayMinutes=0）时不要按原定时刻自动推成已起飞，
                // 否则刚收到「延误」通知，过了原定起飞时间卡片就自己变成「飞行中」了
                val expected = trip.departAt + live.delayMinutes * 60_000L
                if (live.delayMinutes > 0 && now > expected + 10 * 60_000L) {
                    if (flight) TripStatus.TAKEOFF else TripStatus.DEPARTED
                } else {
                    TripStatus.DELAYED
                }
            }
            else -> if (stage(inferred) > stage(live.status)) inferred else live.status
        }
        return MergedTrip(
            trip = trip,
            // 同上：静态日历票面优先，动态识屏只补日历未写的检票口，避免串台覆盖
            gate = trip.gate.ifBlank { live.gate },
            // 座位不能简单「非空覆盖」：识屏抓到的「06B」会把日历里的「03车06B号」冲掉
            seat = richerText(live.seat, trip.seat),
            status = status,
            delayMinutes = live.delayMinutes,
            note = live.note,
            fromSource = live.source,
            boardingTime = live.boardingTime,
            counter = live.counter,
            baggage = live.baggage,
        )
    }
}
