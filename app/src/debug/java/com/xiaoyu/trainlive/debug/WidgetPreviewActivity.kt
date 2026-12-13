package com.xiaoyu.trainlive.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import com.xiaoyu.trainlive.widget.TripWidgetProvider
import com.xiaoyu.trainlive.widget.TripWidgetProvider.Snap
import java.io.File

/**
 * 仅 debug：把小组件的真实渲染结果画成 PNG。
 *
 * 为什么需要它：桌面 / 负一屏小组件由**桌面进程**渲染，adb screencap 截不到；
 * 而且 add widget 只能靠手指长按，没法自动验证。这里走的是同一条路径 ——
 * [TripWidgetProvider.buildViews] 产出的 RemoteViews 直接 apply 成 View，
 * 再量好尺寸画进 Bitmap。布局、渐变、字体全部来自真实资源，
 * 唯一的差别是桌面给的那圈圆角裁切与壁纸。
 *
 * 产物：/sdcard/Android/data/<pkg>/files/widget-preview/ 下的若干 PNG
 */
class WidgetPreviewActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val outDir = File(getExternalFilesDir(null), "widget-preview").apply { mkdirs() }

        data class Case(val name: String, val widthDp: Int, val heightDp: Int, val snap: Snap)

        fun train(
            status: String,
            remain: String,
            progress: Int,
            gate: String = "3",
        ) = Snap(
            no = "G9999", status = status, from = "北京北", to = "包头",
            dep = "18:44", arr = "21:34", seat = "03 车 06B",
            gateLabel = "检票口", gate = gate, remain = remain, date = "12-13",
            progress = progress, flight = false, hasTrip = true,
        )

        val cases = listOf(
            Case("wide-before", 340, 150, train("待发车", "", 0)),
            Case("wide-checking", 340, 150, train("正在检票", "", 3)),
            Case("wide-running", 340, 150, train("运行中", "1 小时 45 分", 48)),
            Case("wide-nearing", 340, 150, train("即将到站", "8 分钟", 92)),
            Case("wide-arrived", 340, 150, train("已到站", "21:34 到站", 100)),
            Case(
                "wide-flight", 340, 150,
                Snap(
                    no = "CA1234", status = "已起飞", from = "首都T3", to = "虹桥T2",
                    dep = "08:30", arr = "10:45", seat = "32A",
                    gateLabel = "登机口", gate = "C12", remain = "1 小时 12 分", date = "12-13",
                    progress = 62, flight = true, hasTrip = true,
                ),
            ),
            Case(
                "wide-idle", 340, 150,
                Snap(
                    no = "TrainLive", status = "", from = "暂无行程", to = "",
                    dep = "", arr = "", seat = "—", gateLabel = "检票口", gate = "—",
                    remain = "", date = "12-13", progress = 0, flight = false, hasTrip = false,
                ),
            ),
            Case("small-running", 160, 160, train("运行中", "1h45m", 48)),
            Case(
                "small-flight", 160, 160,
                Snap(
                    no = "CA1234", status = "已起飞", from = "首都T3", to = "虹桥T2",
                    dep = "08:30", arr = "10:45", seat = "32A",
                    gateLabel = "登机口", gate = "C12", remain = "1h12m", date = "12-13",
                    progress = 62, flight = true, hasTrip = true,
                ),
            ),
        )

        cases.forEach { case ->
            runCatching { renderAndSave(case.name, case.widthDp, case.heightDp, case.snap, outDir) }
        }
        finish()
    }

    private fun renderAndSave(
        name: String,
        widthDp: Int,
        heightDp: Int,
        snap: Snap,
        outDir: File,
    ) {
        val rv = TripWidgetProvider.buildViews(this, snap, widthDp)
        val root = FrameLayout(this)
        val view: View = rv.apply(this, root)

        val d = resources.displayMetrics.density
        val w = (widthDp * d).toInt()
        val h = (heightDp * d).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, w, h)

        // 透明底：卡片自己的纸面底色留着，方便后面往壁纸上贴
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.TRANSPARENT)
        view.draw(c)

        File(outDir, "$name.png").outputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
