package com.xiaoyu.trainlive.extra

import android.graphics.Bitmap
import android.view.View
import android.widget.RemoteViews
import com.xiaoyu.trainlive.R

/** 航班实况卡数据（登机口大字 + 航班/起飞 + 登机/值机两行小字） */
data class FlightCardData(
    val badge: Bitmap,
    val label: String,
    val status: String,
    /** 大字：登机口 / 起飞时间 / 航班号 */
    val big: String,
    /** 大字后缀：登机口 / 起飞 / 航班 */
    val suffix: String,
    /** 副行：航班号 · 起飞时间 */
    val sub: String,
    /** 详情行：登机时间 · 值机柜台 */
    val detail: String,
    val accentDay: Int,
    val accentNight: Int,
    val bigTextSizeSp: Int = 30,
    val mono: Boolean = false,
)

object FlightCard {

    private const val L_INK = 0xFF16181C.toInt()
    private const val L_SUB = 0xFF3C424A.toInt()
    private const val L_FAINT = 0xFF8A9098.toInt()
    private const val D_INK = 0xFFF2F5F9.toInt()
    private const val D_SUB = 0xFFD2D7DE.toInt()
    private const val D_FAINT = 0xFF9AA1AA.toInt()

    fun bind(rv: RemoteViews, night: Boolean, d: FlightCardData) {
        val ink = if (night) D_INK else L_INK
        val subColor = if (night) D_SUB else L_SUB
        val faint = if (night) D_FAINT else L_FAINT
        val accent = if (night) d.accentNight else d.accentDay

        rv.setImageViewBitmap(R.id.fl_badge, d.badge)
        rv.setTextViewText(R.id.fl_label, d.label)
        rv.setTextColor(R.id.fl_label, subColor)
        rv.setTextViewText(R.id.fl_status, d.status)
        rv.setTextColor(R.id.fl_status, accent)

        rv.setTextViewText(R.id.fl_big, d.big)
        rv.setTextColor(R.id.fl_big, accent)
        rv.setFloat(R.id.fl_big, "setTextSize", d.bigTextSizeSp.toFloat())
        rv.setTextViewText(R.id.fl_suffix, d.suffix)
        rv.setTextColor(R.id.fl_suffix, subColor)

        if (d.sub.isNotBlank()) {
            rv.setViewVisibility(R.id.fl_sub, View.VISIBLE)
            rv.setTextViewText(R.id.fl_sub, d.sub)
            rv.setTextColor(R.id.fl_sub, subColor)
        } else {
            rv.setViewVisibility(R.id.fl_sub, View.GONE)
        }
        if (d.detail.isNotBlank()) {
            rv.setViewVisibility(R.id.fl_detail, View.VISIBLE)
            rv.setTextViewText(R.id.fl_detail, d.detail)
            rv.setTextColor(R.id.fl_detail, faint)
        } else {
            rv.setViewVisibility(R.id.fl_detail, View.GONE)
        }
    }
}
