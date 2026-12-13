package com.uinnova.trainlive.data

/**
 * 一趟行程 / 一个实况事件。
 *
 * 两类场景共用此模型，靠 [kind] 区分：
 *  - TRAIN / FLIGHT：来自日历或订票 App 抓拍，from/to 是站点机场，departAt 是发车/起飞时刻
 */
data class Trip(
    /** 事件唯一 ID，用作通知与闹钟的唯一标识 */
    val eventId: Long,
    /** 车次 G1234 / 航班 CA1234 */
    val trainNo: String,
    /** 出发地（站点/机场） */
    val fromStation: String,
    /** 到达地（站点/机场） */
    val toStation: String,
    /** 开始时间戳（毫秒）：发车 / 起飞 */
    val departAt: Long,
    /** 结束时间戳（毫秒），解析不到则为 0 */
    val arriveAt: Long,
    /** 座位号，解析不到为空 */
    val seat: String,
    /** 检票口 / 登机口，解析不到为空 */
    val gate: String,
    /** 原始标题/正文，用于兜底展示 */
    val rawTitle: String,
    /** 场景类型，默认 TRAIN 以保证旧数据兼容 */
    val kind: TripKind = TripKind.TRAIN,
) {
    /** 是否已开始（发车/起飞） */
    fun isDeparted(now: Long = System.currentTimeMillis()): Boolean = now >= departAt

    /** 是否已结束（有结束时间时） */
    fun isArrived(now: Long = System.currentTimeMillis()): Boolean =
        arriveAt > 0 && now >= arriveAt

    /** 火车/航班统一提前 2 小时进入窗口 */
    fun leadMinutes(): Int = 120

    /**
     * 是否处于「活跃展示窗口」：开始前 [leadMinutes] 分钟内 ~ 结束后 30 分钟内。
     */
    fun isActive(
        now: Long = System.currentTimeMillis(),
        lead: Int = leadMinutes(),
    ): Boolean {
        val windowStart = departAt - lead * 60_000L
        val windowEnd = if (arriveAt > 0) arriveAt + 30 * 60_000L else departAt + tailMs()
        return now in windowStart..windowEnd
    }

    /** 没有到达时间时，发车/起飞后 3 小时内算进行中 */
    fun tailMs(): Long = 3 * 60 * 60_000L

    /** 距开始还有多少毫秒（已开始返回 0） */
    fun millisUntilDepart(now: Long = System.currentTimeMillis()): Long =
        (departAt - now).coerceAtLeast(0)
}
