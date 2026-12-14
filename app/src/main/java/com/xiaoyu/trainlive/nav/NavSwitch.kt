package com.xiaoyu.trainlive.nav

import android.content.Context
import android.content.SharedPreferences

/**
 * 导航实况开关：和火车/航班/电影演出一样独立开关，默认关。
 *
 * 打开后：通知监听里看到高德的导航通知才去绑定 Link SDK，
 * 用户没开导航时不会多占任何资源。
 */
object NavSwitch {
    private const val NAME = "trainlive_nav_switch"
    private const val KEY = "on_nav"

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = sp(context).getBoolean(KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY, enabled).apply()
    }
}
