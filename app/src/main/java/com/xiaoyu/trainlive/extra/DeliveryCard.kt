package com.xiaoyu.trainlive.extra

import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.xiaoyu.trainlive.R

/**
 * 外卖配送实况卡填充器（美团参考样式 / 淘宝闪购 / 京东外卖共用）。
 *
 * 视觉重心在中间「预计送达」大字和 4 节点配送进度时间轴：
 *   stage = 0..3，<=stage 的节点与连线用品牌主色，之后的用灰色；
 * 到 stage=3（即将送达）整条线点亮。
 */
data class DeliveryCardData(
    val badge: android.graphics.Bitmap,
    val label: String,
    val status: String,
    /** 预计送达大字，如「12:35」或「28」 */
    val big: String,
    /** 大字单位，如「」或「分钟」 */
    val unit: String = "",
    /** 大字后副标，如「预计送达」 */
    val suffix: String = "",
    /** 副信息行：骑手 · 距离 · 商家 */
    val sub: String = "",
    /** 当前进度阶段 0..3 */
    val stage: Int,
    /** 4 个节点文案 */
    val nodes: List<String> = listOf("已接单", "已取餐", "配送中", "已送达"),
    val hintTap: String = "点按卡片",
    val hint: String = "打开 App 查看配送详情",
    val accentDay: Int,
    val accentNight: Int,
    /** 大字字号 */
    val bigTextSizeSp: Int = 30,
)

object DeliveryCard {

    private const val L_INK = 0xFF16181C.toInt()
    private const val L_SUB = 0xFF5A6068.toInt()
    private const val L_FAINT = 0xFFA8AEB6.toInt()
    private const val D_INK = 0xFFF2F5F9.toInt()
    private const val D_SUB = 0xFFC4C9D1.toInt()
    private const val D_FAINT = 0xFF6E757E.toInt()

    fun bind(rv: RemoteViews, night: Boolean, d: DeliveryCardData) {
        val ink = if (night) D_INK else L_INK
        val sub = if (night) D_SUB else L_SUB
        val faint = if (night) D_FAINT else L_FAINT
        val accent = if (night) d.accentNight else d.accentDay
        // 连线淡色：白天掺灰，夜间掺白
        val lineOff = if (night) 0x33FFFFFF.toInt() else 0x1F000000

        rv.setImageViewBitmap(R.id.dl_badge, d.badge)
        rv.setTextViewText(R.id.dl_label, d.label)
        rv.setTextColor(R.id.dl_label, ink)
        rv.setTextViewText(R.id.dl_status, d.status)
        rv.setTextColor(R.id.dl_status, accent)

        rv.setTextViewText(R.id.dl_big, d.big)
        rv.setTextColor(R.id.dl_big, accent)
        rv.setFloat(R.id.dl_big, "setTextSize", d.bigTextSizeSp.toFloat())
        rv.setTextViewText(R.id.dl_unit, d.unit)
        rv.setTextColor(R.id.dl_unit, sub)
        rv.setTextViewText(R.id.dl_suffix, d.suffix)
        rv.setTextColor(R.id.dl_suffix, sub)

        if (d.sub.isNotBlank()) {
            rv.setViewVisibility(R.id.dl_sub, View.VISIBLE)
            rv.setTextViewText(R.id.dl_sub, d.sub)
            rv.setTextColor(R.id.dl_sub, faint)
        } else {
            rv.setViewVisibility(R.id.dl_sub, View.GONE)
        }

        val dots = listOf(R.id.dl_dot1, R.id.dl_dot2, R.id.dl_dot3, R.id.dl_dot4)
        val labels = listOf(R.id.dl_label1, R.id.dl_label2, R.id.dl_label3, R.id.dl_label4)
        val lines = listOf(R.id.dl_line1, R.id.dl_line2, R.id.dl_line3)
        val stage = d.stage.coerceIn(0, 3)

        for (i in 0..3) {
            val on = i <= stage
            val c = if (on) accent else faint
            rv.setInt(dots[i], "setColorFilter", c)
            rv.setTextViewText(labels[i], d.nodes.getOrNull(i).orEmpty())
            rv.setTextColor(labels[i], if (on) accent else faint)
        }
        for (i in 0..2) {
            rv.setInt(lines[i], "setBackgroundColor", if (i < stage) accent else lineOff)
        }

        rv.setTextViewText(R.id.dl_hint_tap, d.hintTap)
        rv.setTextColor(R.id.dl_hint_tap, ink)
        rv.setTextViewText(R.id.dl_hint, d.hint)
        rv.setTextColor(R.id.dl_hint, sub)
    }
}
