package com.xiaoyu.trainlive.nav

import android.app.Notification
import java.util.Locale

/**
 * 高德导航通知的识别与兜底解析（L1）。
 *
 * 高德导航那条常驻通知里通常只有「正在导航 / 剩余 X 公里 / 预计 HH:mm 到达」
 * 这类文案，转向指令经常只在它自己的 RemoteViews 里。所以：
 *  - 用这条通知判断「有没有在导航」「是不是结束了」；
 *  - 立即去绑定高德 Link SDK 拿结构化数据（转向/距离/时间）；
 *  - Link 没数据（地铁/公交、绑定失败）时，退回这里的文案正则兜底。
 */
object NavNotify {

    private val NAV_WORD = Regex(
        "导航|开始导航|正在导航|继续导航|到达|前往|去往|目的地|剩余|距目的地|巡航"
    )
    private val END_WORD = Regex(
        "导航结束|已到达|到达终点|已结束|已退出导航|退出导航|已到站|已下车|行程结束"
    )
    private val TURN = Regex("左转|右转|掉头|直行|左前方|右前方|环岛|靠左|靠右|驶入|进入|上桥|下桥")
    private val DIST = Regex("(\\d+(?:\\.\\d+)?)\\s*(km|公里|千米|m|米)", RegexOption.IGNORE_CASE)
    private val MINUTES = Regex("(\\d{1,3})\\s*分钟")
    private val ETA = Regex("预计\\s*(\\d{1,2})[:：](\\d{2})\\s*到达")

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

    /** 通知文案兜底：拆成「主文案 + 副文案」，和结构化数据同一形状 */
    fun fallback(n: Notification): Pair<String, String> {
        val b = body(n)
        val turn = TURN.find(b)?.value
        val dist = DIST.find(b)
        val minutes = MINUTES.find(b)
        val eta = ETA.find(b)

        val distText = dist?.let {
            val v = it.groupValues[1]
            val unitRaw = it.groupValues[2].lowercase(Locale.US)
            val unit = if (unitRaw == "km" || unitRaw == "公里" || unitRaw == "千米") "公里" else "米"
            "$v $unit"
        }
        val etaText = eta?.let { "预计 ${it.groupValues[1]}:${it.groupValues[2]} 到达" }

        val main = when {
            turn != null && distText != null -> "$turn $distText"
            turn != null -> turn
            etaText != null -> etaText
            else -> "正在导航"
        }
        val parts = ArrayList<String>(3)
        if (distText != null && main != "$turn $distText") parts.add("剩余 $distText")
        if (minutes != null) parts.add("${minutes.groupValues[1]} 分钟")
        if (etaText != null && main != etaText) parts.add(etaText)
        val sub = parts.joinToString(" · ").ifBlank { b.take(64) }
        return main to sub
    }
}
