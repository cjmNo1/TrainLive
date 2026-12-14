package com.xiaoyu.trainlive.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * 转向箭头位图：高德的 Link 协议只给 maneuverID，不给图标本体，
 * 所以按 ID 自己画一枚。
 *
 * 为什么画位图而不是用字体/矢量资源：Flyme 渲染实况卡时会覆盖 TextView 颜色，
 * 位图是像素，系统改不动；而且这里只需要 6 种形状，用 Canvas 画比塞十几张
 * 矢量图省事，也方便按传入颜色（亮色/深色卡片）现画。
 */
object NavArrow {

    /**
     * 带圆角底块的转向箭头（方案 C 的右侧插画块 / 顶部来源小方标）：
     * 底块和箭头画进同一张位图，避免依赖 drawable 着色（RemoteViews 改不了 tint）。
     *
     * @param radius 圆角半径（px）
     * @param arrowScale 箭头占底块边长的比例
     */
    fun drawBoxed(
        maneuverId: Int?,
        arrowColor: Int,
        bgColor: Int,
        size: Int,
        radius: Float,
        arrowScale: Float = 0.58f,
    ): Bitmap {
        val s = size.coerceAtLeast(8)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        c.drawRoundRect(RectF(0f, 0f, s.toFloat(), s.toFloat()), radius, radius, bg)
        val inner = (s * arrowScale).toInt().coerceAtLeast(8)
        val arrow = draw(maneuverId, arrowColor, inner)
        val off = (s - inner) / 2f
        c.drawBitmap(arrow, off, off, null)
        return bmp
    }

    fun draw(maneuverId: Int?, color: Int, size: Int): Bitmap {
        val s = size.coerceAtLeast(8)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val S = s.toFloat()
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = S * 0.10f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }

        fun line(vararg pts: Float) = Path().apply {
            moveTo(pts[0] * S, pts[1] * S)
            var i = 2
            while (i + 1 < pts.size) {
                lineTo(pts[i] * S, pts[i + 1] * S)
                i += 2
            }
        }

        fun head(tipX: Float, tipY: Float, dx: Float, dy: Float, len: Float = 0.20f) {
            val n = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (n == 0f) return
            val ux = dx / n
            val uy = dy / n
            val px = -uy
            val py = ux
            val b = len
            val p = Path().apply {
                moveTo(tipX * S, tipY * S)
                lineTo((tipX - ux * b + px * b * 0.62f) * S, (tipY - uy * b + py * b * 0.62f) * S)
                lineTo((tipX - ux * b - px * b * 0.62f) * S, (tipY - uy * b - py * b * 0.62f) * S)
                close()
            }
            c.drawPath(p, fill)
        }

        when (maneuverId) {
            2 -> { // 左转
                c.drawPath(line(0.68f, 0.88f, 0.68f, 0.50f), stroke)
                val q = Path().apply {
                    moveTo(0.68f * S, 0.50f * S)
                    quadTo(0.68f * S, 0.32f * S, 0.48f * S, 0.32f * S)
                    lineTo(0.38f * S, 0.32f * S)
                }
                c.drawPath(q, stroke)
                head(0.12f, 0.32f, -1f, 0f)
            }
            4 -> { // 左前方
                c.drawPath(line(0.64f, 0.88f, 0.46f, 0.38f), stroke)
                head(0.40f, 0.15f, -0.25f, -0.97f)
            }
            3 -> { // 右转
                c.drawPath(line(0.32f, 0.88f, 0.32f, 0.50f), stroke)
                val q = Path().apply {
                    moveTo(0.32f * S, 0.50f * S)
                    quadTo(0.32f * S, 0.32f * S, 0.52f * S, 0.32f * S)
                    lineTo(0.62f * S, 0.32f * S)
                }
                c.drawPath(q, stroke)
                head(0.88f, 0.32f, 1f, 0f)
            }
            5 -> { // 右前方
                c.drawPath(line(0.36f, 0.88f, 0.54f, 0.38f), stroke)
                head(0.60f, 0.15f, 0.25f, -0.97f)
            }
            8, 19 -> { // 掉头
                c.drawPath(line(0.62f, 0.88f, 0.62f, 0.44f), stroke)
                val q = Path().apply {
                    moveTo(0.62f * S, 0.44f * S)
                    quadTo(0.62f * S, 0.20f * S, 0.42f * S, 0.20f * S)
                    quadTo(0.28f * S, 0.20f * S, 0.28f * S, 0.44f * S)
                    lineTo(0.28f * S, 0.54f * S)
                }
                c.drawPath(q, stroke)
                head(0.28f, 0.74f, 0f, 1f)
            }
            11, 12 -> { // 环岛
                val r = 0.23f
                val rect = RectF((0.5f - r) * S, (0.5f - r) * S, (0.5f + r) * S, (0.5f + r) * S)
                c.drawArc(rect, 150f, 215f, false, stroke)
                val ang = Math.toRadians((150f + 215f).toDouble())
                val ex = 0.5f + r * kotlin.math.cos(ang).toFloat()
                val ey = 0.5f + r * kotlin.math.sin(ang).toFloat()
                val tx = -kotlin.math.sin(ang).toFloat()
                val ty = kotlin.math.cos(ang).toFloat()
                head(ex + tx * 0.11f, ey + ty * 0.11f, tx, ty, 0.17f)
            }
            else -> { // 直行 / 未知
                c.drawPath(line(0.50f, 0.90f, 0.50f, 0.30f), stroke)
                head(0.50f, 0.10f, 0f, -1f)
            }
        }
        return bmp
    }
}
