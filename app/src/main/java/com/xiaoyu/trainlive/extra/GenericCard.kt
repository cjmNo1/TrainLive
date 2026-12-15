package com.xiaoyu.trainlive.extra

import android.graphics.Bitmap
import android.view.View
import android.widget.RemoteViews
import com.xiaoyu.trainlive.R

/**
 * 通用扩展实况展开卡填充器（手电筒 / 热点 / 滴滴共用同一个布局）。
 * 只负责把 [data] 按明暗模式写进 RemoteViews；各场景自己管数据源和通知 id。
 */
data class GenericCardData(
    val badge: Bitmap,
    val label: String,
    val status: String,
    val big: String,
    val unit: String = "",
    val suffix: String = "",
    val sub: String = "",
    /** 最多三行（键, 值）；不足的自动隐藏 */
    val rows: List<Pair<String, String>> = emptyList(),
    val hintTap: String = "点按卡片",
    val hint: String = "",
    /** 主色（白天 deeply / 夜间亮色），驱动大数字与状态 chip 文字 */
    val accentDay: Int,
    val accentNight: Int,
    /** 大数字字号（sp），车牌等长文本用小一点 */
    val bigTextSizeSp: Int = 27,
    /** 大数字是否等宽字体（车牌 / 码值用 true） */
    val mono: Boolean = false,
    /** 状态 chip 是否显示 */
    val showStatus: Boolean = true,
    /** 副信息行是否显示 */
    val showSub: Boolean = true,
    /** 底栏提示是否显示 */
    val showHint: Boolean = true,
)

object GenericCard {

    private const val L_INK = 0xFF16181C.toInt()
    private const val L_SUB = 0xFF5A6068.toInt()
    private const val L_FAINT = 0xFF8A9098.toInt()
    private const val L_LINE = 0xFFE5E8ED.toInt()
    private const val D_INK = 0xFFF2F5F9.toInt()
    private const val D_SUB = 0xFFB9BEC6.toInt()
    private const val D_FAINT = 0xFF9AA1AA.toInt()
    private const val D_LINE = 0x22FFFFFF

    /** 把卡片数据写进 RemoteViews（night 由调用方按 FlymeLive.isNight 判断） */
    fun bind(rv: RemoteViews, night: Boolean, d: GenericCardData) {
        val ink = if (night) D_INK else L_INK
        val sub = if (night) D_SUB else L_SUB
        val faint = if (night) D_FAINT else L_FAINT
        val line = if (night) D_LINE else L_LINE
        val accent = if (night) d.accentNight else d.accentDay

        rv.setImageViewBitmap(R.id.ge_badge, d.badge)
        rv.setTextViewText(R.id.ge_label, d.label)
        rv.setTextColor(R.id.ge_label, sub)

        if (d.showStatus) {
            rv.setViewVisibility(R.id.ge_status, View.VISIBLE)
            rv.setTextViewText(R.id.ge_status, d.status)
            rv.setTextColor(R.id.ge_status, accent)
        } else {
            rv.setViewVisibility(R.id.ge_status, View.GONE)
        }

        rv.setTextViewText(R.id.ge_big, d.big)
        rv.setTextColor(R.id.ge_big, accent)
        rv.setFloat(R.id.ge_big, "setTextSize", d.bigTextSizeSp.toFloat())
        rv.setTextViewText(R.id.ge_unit, d.unit)
        rv.setTextColor(R.id.ge_unit, sub)
        rv.setTextViewText(R.id.ge_suffix, d.suffix)
        rv.setTextColor(R.id.ge_suffix, sub)

        if (d.showSub && d.sub.isNotBlank()) {
            rv.setViewVisibility(R.id.ge_divider, View.VISIBLE)
            rv.setTextViewText(R.id.ge_sub, d.sub)
            rv.setTextColor(R.id.ge_sub, faint)
        } else {
            rv.setViewVisibility(R.id.ge_sub, View.GONE)
        }
        rv.setInt(R.id.ge_divider, "setBackgroundColor", line)

        val rowIds = listOf(
            Triple(R.id.ge_row1, R.id.ge_k1, R.id.ge_v1),
            Triple(R.id.ge_row2, R.id.ge_k2, R.id.ge_v2),
            Triple(R.id.ge_row3, R.id.ge_k3, R.id.ge_v3),
        )
        rowIds.forEachIndexed { i, (rowId, kId, vId) ->
            if (i < d.rows.size) {
                rv.setViewVisibility(rowId, View.VISIBLE)
                rv.setTextViewText(kId, d.rows[i].first)
                rv.setTextColor(kId, faint)
                rv.setTextViewText(vId, d.rows[i].second)
                rv.setTextColor(vId, ink)
            } else {
                rv.setViewVisibility(rowId, View.GONE)
            }
        }

        if (d.showHint) {
            rv.setViewVisibility(R.id.ge_hint_tap, View.VISIBLE)
            rv.setTextViewText(R.id.ge_hint_tap, d.hintTap)
            rv.setTextColor(R.id.ge_hint_tap, ink)
            rv.setTextViewText(R.id.ge_hint, d.hint)
            rv.setTextColor(R.id.ge_hint, sub)
        } else {
            rv.setViewVisibility(R.id.ge_hint_tap, View.GONE)
            rv.setViewVisibility(R.id.ge_hint, View.GONE)
        }
    }
}
