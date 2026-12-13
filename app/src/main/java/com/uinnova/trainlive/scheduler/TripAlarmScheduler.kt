package com.uinnova.trainlive.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.uinnova.trainlive.data.CalendarRepository
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripStore
import com.uinnova.trainlive.data.TripPrefs

/**
 * ★ 终极省电核心：用 AlarmManager 精确闹钟替代常驻轮询。
 *
 * 为每一趟行程注册 2 个闹钟：
 *   1. 出发前 [LEAD_MIN] 分钟 —— 唤醒前台服务，开始 10s 级倒计时刷新
 *   2. 到站时刻（或兜底发车后 3h）—— 唤醒服务做一次扫描，若无活跃行程则自动 stopSelf
 *
 * 没有行程时，App 不跑任何服务、不持有 WakeLock、不 10 秒轮询，真正零消耗。
 * 日历变化 / 开机 / 装新行程时调用 [rescheduleAll] 重排全部闹钟。
 */
object TripAlarmScheduler {

    private const val TAG = "TripAlarm"
    const val ACTION_START = "com.uinnova.trainlive.ALARM_START"
    const val ACTION_END = "com.uinnova.trainlive.ALARM_END"
    const val EXTRA_EVENT_ID = "event_id"
    const val EXTRA_LEAD_MIN = "lead_min"
    private const val LEAD_MIN = 120 // 提前 2 小时

    /** 系统是否允许精确闹钟（Android 12+ 需用户授权「闹钟和提醒」权限） */
    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    /**
     * 汇总所有行程：系统日历 + 识屏抓拍的行程，去重后重排闹钟。
     */
    fun rescheduleAll(context: Context) {
        try {
            rescheduleAllInner(context)
        } catch (t: Throwable) {
            // 开机广播 / 装新包广播里调到这里，任何异常都不能让进程崩掉
            Log.e(TAG, "重排闹钟失败: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    private fun rescheduleAllInner(context: Context) {
        val trips = collectTrips(context)
        cancelAll(context)

        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val ids = mutableSetOf<Long>()
        var nextAlarm = Long.MAX_VALUE

        trips.forEach { trip ->
            // 已关闭的场景不排
            if (!com.uinnova.trainlive.data.SceneSwitch.isEnabled(trip.kind, context)) return@forEach
            // 窗口外（还没到提前量 / 已彻底结束）不排。
            // 这里用 isActive 而不是 isArrived：票面到达时间只是计划值，
            // 车晚点时按它判结束会连「到站收尾」都排不上，实况中途消失。
            if (!trip.isActive(now)) return@forEach
            val startAt = trip.departAt - trip.leadMinutes() * 60_000L
            val endAt = if (trip.arriveAt > 0) trip.arriveAt + Trip.TAIL_AFTER_ARRIVE_MS
                        else trip.departAt + trip.tailMs()

            if (startAt > now) {
                setAlarm(context, am, startAt, ACTION_START, trip.eventId)
                ids.add(trip.eventId)
                nextAlarm = minOf(nextAlarm, startAt)
            } else {
                // 现在正处于窗口内：立即启动服务（装新包后闹钟被系统清空也靠这条兜住）
                TripMonitorService.start(context)
            }
            if (endAt > now) {
                setAlarm(context, am, endAt, ACTION_END, trip.eventId)
            }
        }

        TripPrefs.saveScheduledIds(ids, context)
        if (nextAlarm != Long.MAX_VALUE) TripPrefs.setNextAlarmAt(nextAlarm, context)
        Log.d(TAG, "重排完成: ${trips.size} 趟行程, ${ids.size} 个起始闹钟, 下次 $nextAlarm")
    }

    /** 取消所有已注册的闹钟 */
    fun cancelAll(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        TripPrefs.loadScheduledIds(context).forEach { id ->
            am.cancel(pendingIntent(context, ACTION_START, id))
            am.cancel(pendingIntent(context, ACTION_END, id))
        }
        TripPrefs.saveScheduledIds(emptySet(), context)
    }

    /** 立即检查一次：若当前有活跃行程就启动服务（供开机/日历变化调用） */
    fun startIfActive(context: Context) {
        try {
            val trips = collectTrips(context)
            val now = System.currentTimeMillis()
            if (trips.any { trip ->
                    com.uinnova.trainlive.data.SceneSwitch.isEnabled(trip.kind, context) &&
                        trip.isActive(now, trip.leadMinutes())
                }) {
                TripMonitorService.start(context)
                Log.d(TAG, "检测到当前有活跃行程，启动服务")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startIfActive 失败: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    private fun collectTrips(context: Context): List<Trip> {
        val result = mutableListOf<Trip>()
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_CALENDAR
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            result.addAll(CalendarRepository(context).loadUpcomingTrips())
        }
        // 合并识屏抓拍的行程，按 车次+发车时间 去重
        val seen = result.map { it.trainNo to it.departAt }.toSet()
        TripPrefs.pruneCapturedTrips(context)
        result.addAll(TripPrefs.loadCapturedTrips(context)
            .filter { (it.trainNo to it.departAt) !in seen })
        // 用户手动补的到达时间要参与窗口计算与收尾闹钟
        return result.map { TripStore.withOverride(it) }
    }

    private fun setAlarm(
        context: Context,
        am: AlarmManager,
        triggerAt: Long,
        action: String,
        eventId: Long,
    ) {
        val pi = pendingIntent(context, action, eventId)
        try {
            if (canScheduleExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                // 无精确闹钟权限时降级为宽松闹钟（仍会在窗口附近唤醒）
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            Log.d(TAG, "设置闹钟 $action id=$eventId @ $triggerAt")
        } catch (e: Throwable) {
            Log.e(TAG, "设置闹钟失败: ${e.message}")
        }
    }

    private fun pendingIntent(context: Context, action: String, eventId: Long): PendingIntent {
        val intent = Intent(context, AlarmTriggerReceiver::class.java).setAction(action)
            .putExtra(EXTRA_EVENT_ID, eventId)
            .putExtra(EXTRA_LEAD_MIN, LEAD_MIN)
        val reqCode = if (action == ACTION_START) eventId.toInt()
                      else eventId.toInt() xor 0x40000000
        val immutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutable
        return PendingIntent.getBroadcast(context, reqCode, intent, flags)
    }
}
