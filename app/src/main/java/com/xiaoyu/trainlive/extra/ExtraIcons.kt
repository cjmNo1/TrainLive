package com.xiaoyu.trainlive.extra

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat

/** 把矢量图标 / 文字渲染成位图（Flyme 实况卡片和胶囊里系统会覆盖 tint，位图最稳） */
object ExtraIcons {

    fun render(context: Context, resId: Int, color: Int, sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val d = runCatching { ContextCompat.getDrawable(context, resId) }.getOrNull()
        if (d != null) {
            val copy: Drawable = d.mutate()
            copy.setBounds(0, 0, sizePx, sizePx)
            copy.setTint(color)
            copy.draw(canvas)
        }
        return bmp
    }

    /**
     * 带圆角底块的图标位图（方案 B 的顶栏小方标、右侧复制方块）。
     * 底块和图标画在同一张位图里，不依赖 drawable 着色或 RemoteViews tint。
     *
     * @param radius 圆角半径（px）
     * @param iconScale 图标占底块边长的比例
     */
    fun renderBoxed(
        context: Context,
        resId: Int,
        iconColor: Int,
        bgColor: Int,
        sizePx: Int,
        radius: Float,
        iconScale: Float = 0.6f,
    ): Bitmap {
        val s = sizePx.coerceAtLeast(8)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(android.graphics.RectF(0f, 0f, s.toFloat(), s.toFloat()), radius, radius, bg)
        val inner = (s * iconScale).toInt().coerceAtLeast(8)
        val icon = render(context, resId, iconColor, inner)
        val off = (s - inner) / 2f
        canvas.drawBitmap(icon, off, off, null)
        return bmp
    }

    /** 文字/符号位图（留给以后扩展） */
    fun textBitmap(text: String, color: Int, sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = sizePx * 0.72f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val fm = paint.fontMetrics
        canvas.drawText(text, sizePx / 2f, sizePx / 2f - (fm.ascent + fm.descent) / 2f, paint)
        return bmp
    }
}
