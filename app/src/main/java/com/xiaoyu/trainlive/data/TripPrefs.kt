package com.xiaoyu.trainlive.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 本地持久化：进程被杀 / 重启后，动态状态和「识屏抓到的行程」都不丢。
 * 用 SharedPreferences 存分隔字符串，不引第三方 JSON 库。
 */
object TripPrefs {
    private const val NAME = "trainlive_prefs"
    private const val KEY_LIVE = "live_states"
    private const val KEY_TRIPS = "captured_trips"
    private const val KEY_SCHEDULED = "scheduled_event_ids"
    private const val KEY_NEXT_ALARM = "next_alarm_at"
    private const val KEY_ARRIVE_AUTO = "arrive_auto"
    private const val KEY_EDITS = "trip_edits"
    private const val SEP = "\u001f" // 单元分隔符，正常文本不会出现

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun enc(vararg fields: Any?): String =
        fields.joinToString(SEP) { (it?.toString() ?: "").replace(SEP, " ") }

    // ---------- 动态状态 ----------

    fun saveLiveStates(states: Collection<TripLiveState>, context: Context) {
        val set = states.map { s ->
            // seat 追加在末尾，兼容旧数据（旧记录无第 9 段）
            enc(s.trainNo, s.gate, s.delayMinutes, s.status.name, s.note, s.source, s.updatedAt, s.kind.name, s.seat)
        }.toSet()
        sp(context).edit().putStringSet(KEY_LIVE, set).apply()
    }

    fun loadLiveStates(context: Context): List<TripLiveState> =
        (sp(context).getStringSet(KEY_LIVE, emptySet()) ?: emptySet()).mapNotNull { raw ->
            val p = raw.split(SEP)
            if (p.size < 7) null else try {
                TripLiveState(
                    trainNo = p[0],
                    gate = p[1],
                    delayMinutes = p[2].toIntOrNull() ?: 0,
                    status = runCatching { TripStatus.valueOf(p[3]) }
                        .getOrDefault(TripStatus.UPCOMING),
                    note = p[4],
                    source = p[5],
                    updatedAt = p[6].toLongOrNull() ?: 0L,
                    kind = if (p.size >= 8) TripKind.from(p[7]) else TripKind.TRAIN,
                    seat = if (p.size >= 9) p[8] else "",
                )
            } catch (e: Throwable) {
                null
            }
        }

    // ---------- 识屏抓到的行程 ----------

    fun loadCapturedTrips(context: Context): List<Trip> =
        (sp(context).getStringSet(KEY_TRIPS, emptySet()) ?: emptySet()).mapNotNull { raw ->
            val p = raw.split(SEP)
            if (p.size < 9) null else try {
                Trip(
                    eventId = p[0].toLong(),
                    trainNo = p[1],
                    fromStation = p[2],
                    toStation = p[3],
                    departAt = p[4].toLong(),
                    arriveAt = p[5].toLong(),
                    seat = p[6],
                    gate = p[7],
                    rawTitle = p[8],
                    kind = if (p.size >= 10) TripKind.from(p[9]) else TripKind.TRAIN,
                )
            } catch (e: Throwable) {
                null
            }
        }

    /** @return true 表示这是新增行程（调用方可据此重新排闹钟） */
    fun addCapturedTrip(trip: Trip, context: Context): Boolean {
        val current = loadCapturedTrips(context).toMutableList()
        if (current.any { it.trainNo == trip.trainNo && it.departAt == trip.departAt }) return false
        current.add(trip)
        saveCapturedTrips(current, context)
        return true
    }

    /**
     * 演示行程：eventId 取负数做标记。
     *
     * 为什么不另起一套存储：演示要走的就是真实渲染链路（状态机 → 胶囊 → 通知卡 →
     * 小组件 → 首页大卡），数据只要长得和真的一样，整条链路就自动跟着动；
     * 单独存一份「假数据」等于把这套逻辑再抄一遍，抄出来的东西必然和真的不一样。
     */
    fun addDemoTrip(trip: Trip, context: Context) {
        // 只换掉同一票种的演示：想连着看火车和航班两种票面时，
        // 注入第二种不该把第一种抹掉
        removeDemoTrips(context, trip.kind)
        addCapturedTrip(trip, context)
    }

    /** 结束演示：清掉负 eventId 的行程；给了 kind 就只清那一种 */
    fun removeDemoTrips(context: Context, kind: TripKind? = null) {
        val kept = loadCapturedTrips(context).filter {
            it.eventId >= 0 || (kind != null && it.kind != kind)
        }
        saveCapturedTrips(kept, context)
    }

    private fun saveCapturedTrips(trips: Collection<Trip>, context: Context) {
        val set = trips.map { t ->
            enc(t.eventId, t.trainNo, t.fromStation, t.toStation, t.departAt,
                t.arriveAt, t.seat, t.gate, t.rawTitle, t.kind.name)
        }.toSet()
        sp(context).edit().putStringSet(KEY_TRIPS, set).apply()
    }

    /** 清掉早已过期的抓拍行程（到站超过 1 天） */
    fun pruneCapturedTrips(context: Context, now: Long = System.currentTimeMillis()) {
        val kept = loadCapturedTrips(context).filter { trip ->
            val end = if (trip.arriveAt > 0) trip.arriveAt else trip.departAt + trip.tailMs()
            now - end < 24 * 3600_000L
        }
        saveCapturedTrips(kept, context)
    }

    // ---------- 12306 自动查到的到达时间 ----------

    /**
     * 行程唯一键：车次 + 发车时刻。
     *
     * 12306「添加到日历」常把事件写成 1 小时占位（13:02–14:02），真实到达（17:03）
     * 根本不写进日历，所以靠「去 12306 时刻表核一次」，查到的值按这个键缓存。
     */
    fun tripKey(trip: Trip): String = "${trip.trainNo}@${trip.departAt}"

    /** 联网查到的到达时刻（毫秒）；没有返回 0 */
    fun getArriveAuto(trip: Trip, context: Context): Long {
        val key = tripKey(trip)
        val raw = (sp(context).getStringSet(KEY_ARRIVE_AUTO, emptySet()) ?: emptySet())
            .firstOrNull { it.substringBefore(SEP) == key } ?: return 0L
        return raw.split(SEP).getOrNull(1)?.toLongOrNull() ?: 0L
    }

    fun setArriveAuto(trip: Trip, arriveAt: Long, context: Context) {
        val key = tripKey(trip)
        val others = (sp(context).getStringSet(KEY_ARRIVE_AUTO, emptySet()) ?: emptySet())
            .filterNot { it.substringBefore(SEP) == key }
        val updated: Set<String> =
            if (arriveAt <= 0L) others.toSet() else others.toSet() + enc(key, arriveAt)
        sp(context).edit().putStringSet(KEY_ARRIVE_AUTO, updated).apply()
    }

    // ---------- 用户手动校正的字段 ----------

    /** 取某趟行程的手动校正；没有返回 null */
    fun getEdit(eventId: Long, context: Context): TripEdit? {
        val key = eventId.toString()
        val raw = (sp(context).getStringSet(KEY_EDITS, emptySet()) ?: emptySet())
            .firstOrNull { it.substringBefore(SEP) == key } ?: return null
        val p = raw.split(SEP)
        if (p.size < 5) return null
        // 兼容 1.16.0 的旧格式（无 name 段）：第 6 段起才是 name
        val hasName = p.size >= 6
        val off = if (hasName) 1 else 0
        return TripEdit(
            eventId = eventId,
            name = if (hasName) p[1] else "",
            departAt = p[1 + off].toLongOrNull() ?: 0L,
            arriveAt = p[2 + off].toLongOrNull() ?: 0L,
            seat = p[3 + off],
            gate = p[4 + off],
        )
    }

    /**
     * 存某趟行程的手动校正；[TripEdit.isEmpty] 时删除该条（= 恢复全自动）。
     */
    fun setEdit(edit: TripEdit, context: Context) {
        val key = edit.eventId.toString()
        val others = (sp(context).getStringSet(KEY_EDITS, emptySet()) ?: emptySet())
            .filterNot { it.substringBefore(SEP) == key }
        val updated: Set<String> =
            if (edit.isEmpty()) others.toSet()
            else others.toSet() + enc(key, edit.name, edit.departAt, edit.arriveAt, edit.seat, edit.gate)
        sp(context).edit().putStringSet(KEY_EDITS, updated).apply()
    }

    // ---------- 闹钟记账 ----------

    fun loadScheduledIds(context: Context): Set<Long> =
        (sp(context).getStringSet(KEY_SCHEDULED, emptySet()) ?: emptySet())
            .mapNotNull { it.toLongOrNull() }.toSet()

    fun saveScheduledIds(ids: Collection<Long>, context: Context) {
        sp(context).edit()
            .putStringSet(KEY_SCHEDULED, ids.map { it.toString() }.toSet()).apply()
    }

    fun setNextAlarmAt(time: Long, context: Context) {
        sp(context).edit().putLong(KEY_NEXT_ALARM, time).apply()
    }

    fun getNextAlarmAt(context: Context): Long =
        sp(context).getLong(KEY_NEXT_ALARM, 0L)
}
