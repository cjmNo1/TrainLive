package com.uinnova.trainlive.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.uinnova.trainlive.data.TripStore

/** 开机 / 时间变更 / 应用更新后，重排全部闹钟；若当前正处于窗口则立即启动服务 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.d("BootReceiver", "收到广播: ${intent.action}，重排闹钟")
        TripStore.init(context.applicationContext)
        TripAlarmScheduler.rescheduleAll(context)
        TripAlarmScheduler.startIfActive(context)
    }
}
