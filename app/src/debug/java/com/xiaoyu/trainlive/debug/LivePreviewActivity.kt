package com.xiaoyu.trainlive.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.xiaoyu.trainlive.notification.LiveCard
import com.xiaoyu.trainlive.notification.LiveCapsule
import java.io.File

/**
 * 仅 debug：把通知面板 / 锁屏上的那张实况卡片画成 PNG。
 *
 * 为什么需要它：这张卡片由 SystemUI 在自己的会话里渲染，`adb screencap`
 * 只截得到结果、截不到「单独一张卡」；而且真机上还压着壁纸、别人的通知、
 * 锁屏小组件。这里走**同一条代码路径** —— [LiveCapsule.buildBigViews] 产出的
 * RemoteViews 直接 apply 成 View，再画进 Bitmap，颜色、字体、轨道全部来自
 * 线上那套，唯一差别是没有外层容器（这里用圆角底板代替）。
 *
 * 产物：/sdcard/Android/data/<pkg>/files/live-preview/ 下的若干 PNG
 */
class LivePreviewActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val outDir = File(getExternalFilesDir(null), "live-preview").apply { mkdirs() }
        val cap = LiveCapsule(this)
        val d = resources.displayMetrics.density

        fun train(
            statusShort: String,
            color: String,
            trailing: String,
            progress: Int,
            gate: String = "6",
        ) = LiveCard(
            trainNo = "G2561",
            route = "北京南 → 上海虹桥",
            seat = "08车12A号",
            gate = gate,
            gateLabel = "检票口",
            statusLabel = statusShort,
            statusShort = statusShort,
            timeText = "21:33",
            statusColor = color,
            isFlight = false,
            fromStation = "北京南",
            toStation = "上海虹桥",
            arriveTimeText = "23:48",
            progress = progress,
            trailing = trailing,
        )

        val flight = LiveCard(
            trainNo = "MU5108",
            route = "首都T3 → 虹桥T2",
            seat = "32A",
            gate = "C12",
            gateLabel = "登机口",
            statusLabel = "飞行中",
            statusShort = "飞行中",
            timeText = "21:29",
            statusColor = "#FF2E7BF6",
            isFlight = true,
            fromStation = "首都T3",
            toStation = "虹桥T2",
            arriveTimeText = "23:09",
            progress = 62,
            trailing = "还有 59 分钟",
        )

        // 明暗由系统决定（走的就是线上那条 isNightMode），
        // 想拍两种就切系统的深色开关各跑一次，不再往用例里塞 flag ——
        // 之前那个 flag 和真实取值不一致，画出来的图从根上就不可信。
        val night = cap.nightCard()
        data class Case(val name: String, val card: LiveCard)

        val cases = listOf(
            Case("train-before", train("待发车", "#FFFF8A3D", "检票口 6", 0)),
            Case("train-checking", train("正在检票", "#FF22C55E", "检票口 6", 3)),
            Case("train-running", train("运行中", "#FF2E7BF6", "还有 1 小时 15 分", 45)),
            Case("train-nearing", train("即将到站", "#FFFF4D4F", "还有 8 分钟", 92)),
            Case("train-arrived", train("已到站", "#FF00C2A8", "23:48 到达", 100)),
            Case("flight-running", flight),
        )

        cases.forEach { case ->
            // 真机上卡片底下是 Flyme 的圆角容器，这里用等价的一块底板代替
            val host = FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 18 * d
                    setColor(if (night) 0xFF23262B.toInt() else Color.WHITE)
                }
                val pad = (6 * d).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val card = cap.buildBigViews(case.card, night)
            host.addView(
                card.apply(this, host),
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )

            val w = (360 * d).toInt()
            host.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val h = host.measuredHeight
            host.layout(0, 0, w, h)

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            host.draw(Canvas(bmp))
            File(outDir, "${case.name}.png").outputStream().use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        finish()
    }
}
