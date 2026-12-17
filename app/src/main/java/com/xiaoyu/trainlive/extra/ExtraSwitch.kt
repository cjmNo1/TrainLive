package com.xiaoyu.trainlive.extra

import android.content.Context
import android.content.SharedPreferences

/**
 * 扩展实况的独立开关（和高德导航、火车/航班一样各管各的）。
 * 验证码默认开；淘宝闪购 / 京东外卖默认关，用户在状态页自行打开，避免凭空多通知。
 *
 * 滴滴实况已移除：滴滴通知只有「正努力赶来 / 行程已结束」两句，
 * 既不含分钟距离、车牌还打码成 **，做不出有实时价值的实况卡，故砍掉。
 */
enum class ExtraFeature(val key: String, val label: String, val defaultOn: Boolean) {
    CODE("code", "验证码 / 取件码", true),
    FLASH("flash", "淘宝闪购", false),
    JD("jd", "京东外卖", false),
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
