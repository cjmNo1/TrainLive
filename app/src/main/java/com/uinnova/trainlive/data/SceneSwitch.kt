package com.uinnova.trainlive.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 场景开关 —— 四类实况（火车/航班/会议/快递）可各自独立启停。
 *
 * 关闭某类后：
 *  - 抓拍层不再写入该类的行程/动态状态
 *  - 闹钟层不再为该类行程排闹钟
 *  - 展示层不再弹出该类胶囊
 *
 * 默认全部开启（保持老用户升级后可继续用火车/航班）。
 */
object SceneSwitch {
    private const val NAME = "trainlive_scene_switch"
    private const val PREFIX = "on_"

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 是否启用某类场景，默认开启 */
    fun isEnabled(kind: TripKind, context: Context): Boolean =
        sp(context).getBoolean(PREFIX + kind.name, true)

    fun setEnabled(kind: TripKind, enabled: Boolean, context: Context) {
        sp(context).edit().putBoolean(PREFIX + kind.name, enabled).apply()
    }

    fun all(context: Context): Map<TripKind, Boolean> =
        TripKind.values().associateWith { isEnabled(it, context) }

    /** 任意一类开启时，全局抓拍服务才有必要工作 */
    fun anyEnabled(context: Context): Boolean =
        TripKind.values().any { isEnabled(it, context) }

    /** 清空所有状态（重置为默认全开） */
    fun reset(context: Context) {
        sp(context).edit().clear().apply()
    }
}
