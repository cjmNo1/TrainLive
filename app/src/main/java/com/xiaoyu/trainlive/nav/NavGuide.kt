package com.xiaoyu.trainlive.nav

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 一份高德导航的结构化快照（来自 Link SDK 的 type4/type5 事件）。
 *
 * 字段都是「高德给了什么就是什么」：读不到就是 null，不补零，
 * 免得把「不知道」画成「0 米」。
 */
data class NavGuide(
    val maneuverId: Int? = null,
    /** 中文转向动作，如「右转」「掉头」；未知 maneuverId 时为 null */
    val maneuver: String? = null,
    /** 到本段末（下一个转向点）的距离，米 */
    val segmentMeters: Long? = null,
    /** 到终点剩余距离，米 */
    val remainMeters: Long? = null,
    /** 到终点剩余时间，秒 */
    val remainSec: Long? = null,
    val curRoad: String = "",
    val nextRoad: String = "",
    /** 0=已停止 1=导航中 2=已到达 */
    val state: Int = 1,
    /** 快照时刻（SystemClock.elapsedRealtime） */
    val at: Long = 0L,
) {
    val arrived: Boolean get() = state == 2

    /** 预计到达时刻，形如 21:35；剩余时间离谱（>24h）时不给 */
    fun eta(now: Long = System.currentTimeMillis()): String? =
        remainSec?.takeIf { it in 1..86_400 }?.let {
            SimpleDateFormat("HH:mm", Locale.US).format(Date(now + it * 1000L))
        }

    /** 大卡主文案：转向 + 段距；没有转向就用预计到达 / 下一段路名 */
    fun title(now: Long = System.currentTimeMillis()): String {
        if (arrived) return "已到达目的地"
        if (state == 0) return "导航已结束"
        val m = maneuver
        if (!m.isNullOrBlank()) {
            val seg = segmentMeters
            return when {
                seg == null -> m
                seg >= 1000 -> "$m ${km(seg)} 公里"
                else -> "$m $seg 米"
            }
        }
        eta(now)?.let { return "预计 $it 到达" }
        return nextRoad.ifBlank { curRoad }.ifBlank { "正在导航" }
    }

    /** 大卡副文案：剩余距离 · 剩余时间 · 预计到达 */
    fun subtitle(now: Long = System.currentTimeMillis()): String {
        if (arrived) return "本次导航已结束"
        if (state == 0) return "导航已退出"
        val parts = ArrayList<String>(4)
        remainMeters?.let { parts.add("剩余 ${distance(it)}") }
        remainSec?.takeIf { it > 0 }?.let { parts.add("${(it + 59) / 60} 分钟") }
        if (maneuver != null || segmentMeters != null) {
            eta(now)?.let { parts.add("预计 $it 到达") }
        }
        if (parts.isEmpty()) {
            val road = nextRoad.ifBlank { curRoad }
            if (road.isNotBlank()) parts.add(road)
        }
        return parts.joinToString(" · ").ifEmpty { "正在导航" }
    }

    /** 方案 C 第二行小字：下一段路名（「进入 建国路」/「沿 xx 行驶」） */
    fun subLine(): String {
        if (arrived) return "本次导航已结束"
        if (state == 0) return "导航已退出"
        if (nextRoad.isNotBlank()) return "进入 $nextRoad"
        if (curRoad.isNotBlank()) return "沿 $curRoad 行驶"
        return ""
    }

    /** 方案 C 顶栏右侧：剩余耗时「9 分钟」 */
    fun durationText(): String {
        // 已到达 / 已结束时主文案已经说明了，顶栏右侧留空，避免重复
        if (arrived || state == 0) return ""
        val sec = remainSec?.takeIf { it > 0 } ?: return ""
        val min = (sec + 59) / 60
        return if (min >= 60) "${min / 60} 小时 ${min % 60} 分" else "$min 分钟"
    }

    /** 方案 C 底栏左侧：『剩余 5.7 公里』；已到达/无数据返回 null */
    fun remainText(): String? {
        if (arrived || state == 0) return null
        val m = remainMeters ?: return null
        return "剩余 ${distance(m)}"
    }

    /**
     * 状态栏胶囊只放得下几个字（Flyme 胶囊定宽，约 6 个窄字符），
     * 这里只留「动作 + 最短距离」，其余信息在大卡里。
     */
    fun capsuleText(now: Long = System.currentTimeMillis()): String {
        if (arrived) return "已到达"
        if (state == 0) return "导航结束"
        val m = maneuver
        if (!m.isNullOrBlank()) {
            val short = SHORT[m] ?: m
            val seg = segmentMeters
            return when {
                seg == null -> short
                seg >= 1000 -> "$short${km(seg)}km"
                else -> "$short${seg}m"
            }
        }
        eta(now)?.let { return "${it}到" }
        return "导航中"
    }

    companion object {
        private val SHORT = mapOf(
            "左转" to "左转",
            "右转" to "右转",
            "向左前方行驶" to "左前",
            "向右前方行驶" to "右前",
            "向左后方转弯" to "左后",
            "向右后方转弯" to "右后",
            "掉头" to "掉头",
            "直行" to "直行",
            "进入环岛" to "环岛",
            "驶出环岛" to "出环岛",
            "顺行" to "直行",
        )

        /** 5.7 公里 / 300 米 */
        fun distance(meters: Long): String =
            if (meters >= 1000) "${km(meters)} 公里" else "$meters 米"

        private fun km(meters: Long): String =
            String.format(Locale.US, "%.1f", meters / 1000.0)
    }
}
