package com.xiaoyu.trainlive.nav

import android.app.Notification
import java.util.Locale

/**
 * 高德导航通知的识别与兜底解析（L1）。
 *
 * 高德 Link SDK（车机/眼镜那套）只对驾车类（驾车/摩托）下发结构化引导，
 * 步行 / 骑行导航拿不到 type4 的转向数据，只能退回这条通知文案。
 * 所以这里尽量把通知里能读到的信息都抠出来：模式、转向、距离、时长、ETA、目的地，
 * 拼成和结构化数据同一形状的「主文案 + 副文案」。
 */
enum class NavMode(val label: String, val ongoing: String) {
    WALK("步行", "步行导航中"),
    MOTO("摩托", "摩托导航中"),
    RIDE("骑行", "骑行导航中"),
    TRANSIT("公交", "公交导航中"),
    DRIVE("驾车", "驾车导航中"),
    UNKNOWN("", "正在导航"),
}

/** 兜底文案：主文案、副文案、识别出的出行模式 */
data class NavText(val main: String, val sub: String, val mode: NavMode = NavMode.UNKNOWN)

object NavNotify {

    private val NAV_WORD = Regex(
        "导航|开始导航|正在导航|继续导航|到达|前往|去往|目的地|剩余|距目的地|巡航"
    )
    private val END_WORD = Regex(
        "导航结束|已到达|到达终点|已结束|已退出导航|退出导航|已到站|已下车|行程结束"
    )
    private val TURN = Regex(
        "向左前方|向右前方|向左后方|向右后方|左前方|右前方|左后方|右后方|" +
            "左转|右转|掉头|直行|环岛|靠左|靠右|驶入|驶出|进入|上匝道|下匝道|上桥|下桥|出口"
    )
    private val DIST = Regex(
        "(\\d+(?:\\.\\d+)?|[零〇一二两三四五六七八九十百千]+)\\s*(公里|千米|km|米|m)(?![A-Za-z])",
        RegexOption.IGNORE_CASE,
    )
    private val HOUR_MIN = Regex(
        "([0-9]+(?:\\.[0-9]+)?|[零〇一二两三四五六七八九十百]+)\\s*小时\\s*(?:([0-9]+)\\s*(?:分钟|分))?"
    )
    private val MINUTES = Regex("([0-9]{1,3})\\s*(?:分钟|分)")
    private val ETA_1 = Regex("预计\\s*([0-9]{1,2})[:：]([0-9]{2})")
    private val ETA_2 = Regex("([0-9]{1,2})[:：]([0-9]{2})\\s*(?:到达|到)")
    private val DEST = Regex("(?:前往|去往|导航到|驶向)\\s*([^,，。!！?？\\s]{2,16})")
    private val MODE_1 = Regex("步行|走路|徒步")
    private val MODE_2 = Regex("摩托车|摩托")
    private val MODE_3 = Regex("骑行|骑车|单车|自行车|电动车")
    private val MODE_4 = Regex("公交|地铁|乘车|巴士")
    private val MODE_5 = Regex("驾车|开车|驾驶|行车")
    private val MODE_WORD = Regex(
        "步行导航中|骑行导航中|驾车导航中|公交导航中|摩托导航中|步行|骑行|驾车|公交|地铁|正在导航|导航中"
    )
    private val NOISE = Regex(
        "高德地图|高德|正在导航|导航中|开启导航|导航|约|大约|剩余|还需|距离|预计|到达|到|左右|需要|全程"
    )

    private fun isOngoing(n: Notification): Boolean =
        (n.flags and Notification.FLAG_ONGOING_EVENT) != 0

    /** 可读文本：extras 五个位置 + RemoteViews 反射出来的 setText */
    fun body(n: Notification): String {
        val parts = ArrayList<String>(8)
        val ex = n.extras
        if (ex != null) {
            listOf(
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_BIG_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_INFO_TEXT,
            ).forEach { key ->
                ex.getCharSequence(key)?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            }
        }
        parts.addAll(remoteTexts(n))
        return parts.joinToString(" ")
    }

    /** 反射 RemoteViews 的 mActions，捞所有 setText 的文本（失败就算了） */
    @Suppress("DEPRECATION")
    private fun remoteTexts(n: Notification): List<String> {
        val out = ArrayList<String>(6)
        runCatching {
            val rv = n.contentView ?: n.bigContentView ?: return@runCatching
            val field = rv.javaClass.getDeclaredField("mActions").apply { isAccessible = true }
            val actions = field.get(rv) as? List<*> ?: return@runCatching
            for (a in actions) {
                val cls = a?.javaClass ?: continue
                val method = runCatching {
                    cls.getDeclaredField("methodName").apply { isAccessible = true }.get(a) as? String
                }.getOrNull() ?: continue
                if (method != "setText") continue
                val value = runCatching {
                    cls.getDeclaredField("value").apply { isAccessible = true }.get(a)
                }.getOrNull() ?: continue
                val text = value.toString().trim()
                if (text.isNotEmpty()) out.add(text)
            }
        }
        return out
    }

    /** 正在导航的高德通知：导航字样 + 不是结束态；优先认常驻通知 */
    fun isNav(n: Notification): Boolean {
        val b = body(n)
        if (b.isBlank()) return false
        if (END_WORD.containsMatchIn(b)) return false
        if (!NAV_WORD.containsMatchIn(b)) return false
        return isOngoing(n) || b.contains("正在导航") || b.contains("导航中") || b.contains("剩余")
    }

    fun isEnd(n: Notification): Boolean = END_WORD.containsMatchIn(body(n))

    fun modeOf(text: String): NavMode = when {
        MODE_1.containsMatchIn(text) -> NavMode.WALK
        MODE_2.containsMatchIn(text) -> NavMode.MOTO
        MODE_3.containsMatchIn(text) -> NavMode.RIDE
        MODE_4.containsMatchIn(text) -> NavMode.TRANSIT
        MODE_5.containsMatchIn(text) -> NavMode.DRIVE
        else -> NavMode.UNKNOWN
    }

    /** 通知文案兜底：拆成「主文案 + 副文案」，和结构化数据同一形状 */
    fun fallback(n: Notification): NavText {
        val b = body(n)
        val mode = modeOf(b)
        val turn = TURN.find(b)?.value
        val distText = DIST.find(b)?.let {
            parseNum(it.groupValues[1])?.let { v -> distance(v, it.groupValues[2]) }
        }
        val durText = durationOf(b)
        val etaText = etaOf(b)
        val dest = DEST.find(b)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

        val main = when {
            turn != null && distText != null -> "$turn $distText"
            turn != null -> turn
            distText != null -> "剩余 $distText"
            etaText != null -> etaText
            mode != NavMode.UNKNOWN -> mode.ongoing
            else -> "正在导航"
        }
        val parts = ArrayList<String>(4)
        if (distText != null && !main.contains(distText)) parts.add("剩余 $distText")
        if (durText != null && !main.contains(durText)) parts.add(durText)
        if (etaText != null && main != etaText) parts.add(etaText)
        if (mode != NavMode.UNKNOWN && !main.contains(mode.label) && main != mode.ongoing) {
            parts.add(mode.ongoing)
        }
        if (dest != null && !main.contains(dest)) parts.add("前往 $dest")
        if (parts.isEmpty()) leftover(b)?.let { parts.add(it) }
        return NavText(main, parts.joinToString(" · "), mode)
    }

    private fun durationOf(text: String): String? {
        HOUR_MIN.find(text)?.let { m ->
            val h = parseNum(m.groupValues[1]) ?: return@let
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val hText = if (h == h.toLong().toDouble()) h.toLong().toString() else trim(h)
            val mText = if (mins > 0) " $mins 分钟" else ""
            return "$hText 小时$mText"
        }
        MINUTES.find(text)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull() ?: return@let
            return "$mins 分钟"
        }
        return null
    }

    private fun etaOf(text: String): String? {
        ETA_1.find(text)?.let { m ->
            return "预计 ${m.groupValues[1]}:${m.groupValues[2]} 到达"
        }
        ETA_2.find(text)?.let { m ->
            return "预计 ${m.groupValues[1]}:${m.groupValues[2]} 到达"
        }
        return null
    }

    /** 去掉已知信息后还剩点什么（路名/目的地），没有就返回 null，不把「高德地图 导航中」硬塞进副文案 */
    private fun leftover(text: String): String? {
        var t = text
        listOf(TURN, DIST, HOUR_MIN, MINUTES, ETA_1, ETA_2).forEach { t = it.replace(t, " ") }
        t = MODE_WORD.replace(t, " ")
        t = NOISE.replace(t, " ")
        val tokens = t.split(Regex("[\\s,，。·|/:：;；!！?？]+"))
            .map { it.trim() }
            .filter { it.length in 2..24 }
        if (tokens.isEmpty()) return null
        return tokens.take(2).joinToString(" ")
    }

    private fun parseNum(raw: String): Double? {
        raw.toDoubleOrNull()?.let { return it }
        var section = 0
        var number = 0
        var any = false
        for (ch in raw) {
            when (ch) {
                '零', '〇' -> { number = 0; any = true }
                '一' -> { number = 1; any = true }
                '二', '两' -> { number = 2; any = true }
                '三' -> { number = 3; any = true }
                '四' -> { number = 4; any = true }
                '五' -> { number = 5; any = true }
                '六' -> { number = 6; any = true }
                '七' -> { number = 7; any = true }
                '八' -> { number = 8; any = true }
                '九' -> { number = 9; any = true }
                '十' -> {
                    section += (if (number == 0) 1 else number) * 10
                    number = 0
                    any = true
                }
                '百' -> {
                    section += (if (number == 0) 1 else number) * 100
                    number = 0
                    any = true
                }
                '千' -> {
                    section += (if (number == 0) 1 else number) * 1000
                    number = 0
                    any = true
                }
                else -> return null
            }
        }
        return if (any) (section + number).toDouble() else null
    }

    private fun distance(meters: Double, rawUnit: String): String {
        val unit = rawUnit.lowercase(Locale.US)
        val isKm = unit == "km" || unit == "公里" || unit == "千米"
        val m = if (isKm) meters * 1000 else meters
        return if (m >= 1000) "${trim(m / 1000.0)} 公里" else "${trim(m)} 米"
    }

    private fun trim(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format(Locale.US, "%.1f", v)
}
