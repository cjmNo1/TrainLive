package com.xiaoyu.trainlive.extra

import android.content.Context
import android.content.SharedPreferences

/**
 * 扩展实况的独立开关（和高德导航、火车/航班一样各管各的）。
 * 验证码 / 取件码默认开。
 *
 * 滴滴与外卖（淘宝闪购 / 京东外卖）实况均已移除：
 * 通知文案不稳定、有效字段缺失，做不出有实时价值的卡片，故砍掉。
 */
enum class ExtraFeature(val key: String, val label: String, val defaultOn: Boolean) {
    CODE("code", "验证码 / 取件码", true),
}

object ExtraSwitch {
    private const val NAME = "trainlive_extra_switches"

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context, feature: ExtraFeature): Boolean =
        sp(context).getBoolean(feature.key, feature.defaultOn)

    fun setEnabled(context: Context, feature: ExtraFeature, enabled: Boolean) {
        sp(context).edit().putBoolean(feature.key, enabled).apply()
    }

    fun enabledList(context: Context): List<ExtraFeature> =
        ExtraFeature.values().filter { isEnabled(context, it) }
}
