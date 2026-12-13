package com.xiaoyu.trainlive.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.xiaoyu.trainlive.data.TripStore

/**
 * 日历 / 行程变化时，重排闹钟。
 * 测试：adb shell am broadcast -a com.xiaoyu.trainlive.CALENDAR_CHANGED -n 包/.scheduler.CalendarChangeReceiver
 */
class CalendarChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.d("CalendarChangeReceiver", "行程变化，重排闹钟")
        TripStore.init(context.applicationContext)
        TripAlarmScheduler.rescheduleAll(context)
        TripAlarmScheduler.startIfActive(context)
    }
}
