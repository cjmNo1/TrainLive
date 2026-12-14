package com.xiaoyu.trainlive.debug

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import com.xiaoyu.trainlive.util.LiveTextParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 解析器自测（**仅 debug 变体**）。
 *
 * 为什么要有它：解析逻辑全靠正则，改一条规则很容易顺手弄坏别的号段，
 * 而真机复现「N398 认不出来」得拿到别人的 12306 订单页。这里用几段真实文案
 * 直接喂给 [LiveTextParser]，结果同时打到 logcat（tag=ParserTest）和屏幕上，
 * `adb logcat -d -s ParserTest` 就能拿结果，不用截图 OCR。
 *
 * 用法：
 *   adb shell am start -n com.xiaoyu.trainlive/com.xiaoyu.trainlive.debug.ParserSelfTestActivity
 */
class ParserSelfTestActivity : Activity() {

    private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

    private val samples = listOf(
        "12306订单页" to
            "本人车票 只显示当前12306账号本人『谢某宇』的出行车票信息 电子发票 " +
            "乘车日期:2026年12月27日 周日 订单号:1314413294 去程 车票当日当次有效 " +
            "07:30 N398 08:09 深圳 12月27日(周日) 东莞东 已支付 成人票 硬座 01车 099号 ¥12.5 " +
            "改签 退票 变更到站 立即候补",

        "12306短信" to
            "您购买的从深圳开往东莞东的N398次列车，将于07:30分准时发车[铁路12306]",

        "智行通知" to
            "G2561次 北京南→上海虹桥 开始检票 检票口 8A 座位 08车12A号",

        "纯数字车次" to
            "1461次列车 北京→上海 07:20 正在检票",

        "航班通知" to
            "MU5108 北京首都→上海虹桥 开始登机 登机口 C12 座位 32A",

        "航班（带时刻）" to
            "MU5108 北京首都→上海虹桥 08:30 登机口 C12 座位 32A",

        "临客Y" to
            "Y134 深圳 12月6日 东莞东 已支付 硬座 16车 103号",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val out = StringBuilder()
        out.appendLine("LiveTextParser 自测 · ${fmt.format(Date())}")
        out.appendLine()

        for ((name, text) in samples) {
            out.appendLine("── $name")
            val live = LiveTextParser.parse(text, "selftest")
            out.appendLine(
                if (live == null) "  动态: ✗ null"
                else "  动态: ${live.kind} ${live.trainNo} ${live.status.label} " +
                    "gate=${live.gate.ifBlank { "-" }} seat=${live.seat.ifBlank { "-" }}"
            )
            val trip = LiveTextParser.parseFullTrip(text, "selftest")
            out.appendLine(
                if (trip == null) "  行程: ✗ null"
                else "  行程: ${trip.kind} ${trip.trainNo} " +
                    "${trip.fromStation.ifBlank { "?" }}→${trip.toStation.ifBlank { "?" }} " +
                    "@${fmt.format(Date(trip.departAt))} seat=${trip.seat.ifBlank { "-" }}"
            )
            out.appendLine()
        }

        val body = out.toString()
        body.lineSequence().forEach { Log.i(TAG, it) }

        val tv = TextView(this).apply {
            text = body
            textSize = 11f
            setPadding(48, 48, 48, 48)
            setTextIsSelectable(true)
        }
        setContentView(ScrollView(this).apply { addView(tv) })
    }

    companion object {
        private const val TAG = "ParserTest"
    }
}
