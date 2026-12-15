package com.xiaoyu.trainlive.extra

import android.content.Context
import android.service.notification.StatusBarNotification
import android.util.Log

/** 扩展实况总入口：通知监听服务把所有通知都往这里送一份，各功能自己判断开没开、认不认 */
object ExtraLiveRouter {
    private const val TAG = "ExtraRouter"

    fun onPosted(context: Context, sbn: StatusBarNotification) {
        if (sbn.packageName == context.packageName) return
        runCatching { CodeLiveManager.onNotification(context, sbn) }
            .onFailure { Log.w(TAG, "验证码实况异常: ${it.message}") }
        runCatching { DidiManager.onNotification(context, sbn) }
            .onFailure { Log.w(TAG, "滴滴实况异常: ${it.message}") }
        runCatching { TaobaoFlashManager.onNotification(context, sbn) }
            .onFailure { Log.w(TAG, "淘宝闪购实况异常: ${it.message}") }
        runCatching { JDWaimaiManager.onNotification(context, sbn) }
            .onFailure { Log.w(TAG, "京东外卖实况异常: ${it.message}") }
        runCatching { FlightManager.onNotification(context, sbn) }
            .onFailure { Log.w(TAG, "航班实况异常: ${it.message}") }
    }

    fun onSwitchChanged(context: Context, feature: ExtraFeature, enabled: Boolean) {
        when (feature) {
            ExtraFeature.CODE -> if (!enabled) CodeLiveManager.onSwitchOff(context)
            ExtraFeature.DIDI -> if (!enabled) DidiManager.onSwitchOff(context)
            ExtraFeature.FLASH -> if (!enabled) TaobaoFlashManager.onSwitchOff(context)
            ExtraFeature.JD -> if (!enabled) JDWaimaiManager.onSwitchOff(context)
            ExtraFeature.FLIGHT_LIVE -> if (!enabled) FlightManager.onSwitchOff(context)
        }
    }

}
