package com.xiaoyu.trainlive.notification

import kotlin.math.abs

/**
 * 通知正文末尾的一句「旅途寄语」。
 *
 * 为什么不是每次刷新都随机：通知内容一变就会重新亮一次，
 * 逐次随机会变成骚扰。这里是「稳定随机」—— 同一趟车的同一阶段
 * 永远是同一句，阶段推进（候车 → 行驶 → 将到）才换下一句。
 * 既是小惊喜，也仍然只在关键节点亮一次。
 */
object Blessing {

    /** 候车 / 未发车 */
    private val BEFORE = arrayOf(
        "一路顺风",
        "旅途愉快",
        "出发顺利",
        "坐稳啦",
        "路上不赶时间",
        "今天也是好天气",
    )

    /** 行驶途中 */
    private val RUNNING = arrayOf(
        "窗外风景正好",
        "慢慢来，不着急",
        "记得喝口水",
        "心情比天气好",
        "看看远处的云",
        "这一段路也不错",
        "困了就眯一会儿",
        "耳机里放首歌吧",
    )

    /** 即将到站 */
    private val ARRIVING = arrayOf(
        // 「快到了，收拾下行李」在最宽的状态胶囊（即将降落）旁边会被省略号吃掉半句，
        // 缩短到 5 个字，整句都能显示
        "收拾下行李",
        "马上就到",
        "准备下车啦",
        "到站别忘了回头看",
    )

    /**
     * 已经到站 / 已落地。
     *
     * 必须单独一档：以前只有「未到 / 途中 / 将到」三档，到站后 progress=100
     * 仍然落在 ARRIVING 里，于是「已到站」旁边写着「马上就到」—— 真机上
     * 火车和航班两张卡都命中了这个矛盾文案。
     */
    private val ARRIVED = arrayOf(
        "一路辛苦啦",
        "到站了，慢点走",
        "顺利抵达",
        "好好休息一下",
    )

    /** 航班落地单独一套措辞：说「到站」不对，天上飞的是「落地」 */
    private val ARRIVED_FLIGHT = arrayOf(
        "一路辛苦啦",
        "落地啦，慢点走",
        "顺利抵达",
        "好好休息一下",
    )

    /**
     * @param stage 行程进度 0..100
     * @param seed  同一趟车同一阶段固定不变的种子
     * @param flight 航班：只有「已抵达」这一档需要换措辞（到站 / 落地）
     */
    fun of(stage: Int, seed: String, flight: Boolean = false): String {
        val pool = when {
            stage >= 100 && flight -> ARRIVED_FLIGHT
            stage >= 100 -> ARRIVED
            stage >= 80 -> ARRIVING
            stage >= 10 -> RUNNING
            else -> BEFORE
        }
        // hashCode 可能为负，取绝对值前先规避 Int.MIN_VALUE
        val h = seed.hashCode().let { if (it == Int.MIN_VALUE) 0 else it }
        return pool[abs(h) % pool.size]
    }
}
