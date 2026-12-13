package com.uinnova.trainlive.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.uinnova.trainlive.data.TripStore

/** 接收精确闹钟：到点唤醒服务，或到站后触发一次扫描 */
class AlarmTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TripStore.init(context.applicationContext)
        when (intent.action) {
            TripAlarmScheduler.ACTION_START -> {
                val id = intent.getLongExtra(TripAlarmScheduler.EXTRA_EVENT_ID, -1L)
                Log.d(TAG, "发车前闹钟触发 id=$id，启动服务")
                TripMonitorService.start(context)
            }
            TripAlarmScheduler.ACTION_END -> {
                Log.d(TAG, "到站闹钟触发，扫描一次（无活跃行程将自动停止）")
                TripMonitorService.start(context)
            }
        }
    }

    companion object {
        private const val TAG = "AlarmTrigger"
    }
}
