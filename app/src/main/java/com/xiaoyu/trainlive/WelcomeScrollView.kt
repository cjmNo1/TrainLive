package com.xiaoyu.trainlive

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 引导页专用横向滚动容器：一次手势最多翻一页。
 *
 * 原生 HorizontalScrollView 的 fling 惯性很大，快速一划会连着滑过 2~3 页，
 * 在引导页里很像「页面自己跑」。这里做两件事：
 *  1. 直接掐掉系统 fling，松手后没有惯性；
 *  2. 拖拽过程中把 scrollX 限制在起始页的 ±1 页内，手指划再远也只到相邻页；
 *  3. 松手时按位移决定翻到相邻页还是留在原页，再平滑对齐。
 */
class WelcomeScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : HorizontalScrollView(context, attrs) {

    /** 由 WelcomeActivity 在布局完成后注入 */
    var pageWidth: Int = 0
    var pageCount: Int = 4

    private var downScrollX = 0
    private var dragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downScrollX = scrollX
            dragging = false
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downScrollX = scrollX
                dragging = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val diff = scrollX - downScrollX
                val base = basePage()
                val target = if (pageWidth > 0 && abs(diff) > pageWidth / 6) {
                    base + if (diff > 0) 1 else -1
                } else {
                    base
                }
                dragging = false
                val handled = super.onTouchEvent(ev)
                if (pageWidth > 0) {
                    smoothScrollTo(target.coerceIn(0, pageCount - 1) * pageWidth, 0)
                }
                return handled
            }
        }

        val handled = super.onTouchEvent(ev)
        if (dragging && pageWidth > 0) {
            // 一次手势只允许在起始页的相邻页之间移动
            val base = basePage()
            val min = (base - 1).coerceAtLeast(0) * pageWidth
            val max = (base + 1).coerceAtMost(pageCount - 1) * pageWidth
            if (scrollX < min) scrollTo(min, 0)
            if (scrollX > max) scrollTo(max, 0)
        }
        return handled
    }

    /** 不要系统惯性，否则一划仍然会连滑多页 */
    override fun fling(velocityX: Int) {
    }

    private fun basePage(): Int =
        (downScrollX.toFloat() / pageWidth.coerceAtLeast(1)).roundToInt()
            .coerceIn(0, pageCount - 1)
}
