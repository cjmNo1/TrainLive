package com.xiaoyu.trainlive.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 场景开关 —— 火车 / 航班 / 电影演出 / 充电四类实况可各自独立启停。
 *
 * 关闭某类后：
 *  - 抓拍层不再写入该类的行程/动态状态
 *  - 闹钟层不再为该类行程排闹钟
 *  - 展示层不再弹出该类胶囊
 *  - 充电场景还会立刻撤下充电通知、停掉电量监听
 *
 * 老场景（火车/航班）默认开启，保持升级后照常可用；
 * 新场景（电影演出/充电）默认关闭，想用再去首页打开。
 */
object SceneSwitch {
    private const val NAME = "trainlive_scene_switch"
    private const val PREFIX = "on_"

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 是否启用某类场景：老场景默认开，新场景默认关 */
    fun isEnabled(kind: TripKind, context: Context): Boolean =
        sp(context).getBoolean(PREFIX + kind.name, kind.defaultEnabled)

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
