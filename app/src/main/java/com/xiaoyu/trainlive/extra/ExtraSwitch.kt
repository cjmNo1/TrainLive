package com.xiaoyu.trainlive.extra

import android.content.Context
import android.content.SharedPreferences

/**
 * 扩展实况的独立开关（和高德导航、火车/航班一样各管各的）。
 * 目前只有「验证码 / 取件码」一项，只在你收到验证码 / 取件码时出现，默认开。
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
