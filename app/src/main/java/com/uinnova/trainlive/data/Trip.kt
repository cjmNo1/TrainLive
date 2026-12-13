package com.uinnova.trainlive.data

/**
 * 一趟行程 / 一个实况事件。
 *
 * 四类场景共用此模型，靠 [kind] 区分：
 *  - TRAIN / FLIGHT：来自日历或订票 App 抓拍，from/to 是站点机场，departAt 是发车轮时刻
 *  - MEETING：来自微信/企微聊天消息抓拍，fromStation 复用为会议主题，departAt 是开会时刻
 *  - EXPRESS：来自快递 App 通知/读屏抓拍，trainNo 复用为快递单号，departAt 是派送/预计送达时刻
 */
data class Trip(
    /** 事件唯一 ID，用作通知与闹钟的唯一标识 */
    val eventId: Long,
    /** 票号/会议号/快递单号：车次 G1234 / 航班 CA1234 / 会议号 / 快递单号 */
    val trainNo: String,
    /** 出发地（会议复用为会议主题） */
    val fromStation: String,
    /** 到达地（会议/快递复用为地点/收件地） */
    val toStation: String,
    /** 开始时间戳（毫秒）：发车 / 开会 / 派送 */
    val departAt: Long,
    /** 结束时间戳（毫秒），解析不到则为 0 */
    val arriveAt: Long,
    /** 座位 / 会议室 / 取件码，解析不到为空 */
    val seat: String,
    /** 检票口 / 登机口 / 会议平台（腾讯会议/企微），解析不到为空 */
    val gate: String,
    /** 原始标题/正文，用于兜底展示 */
    val rawTitle: String,
    /** 场景类型，默认 TRAIN 以保证旧数据兼容 */
    val kind: TripKind = TripKind.TRAIN,
) {
    /** 是否已开始（发车/开会/派送） */
    fun isDeparted(now: Long = System.currentTimeMillis()): Boolean = now >= departAt

    /** 是否已结束（有结束时间时） */
    fun isArrived(now: Long = System.currentTimeMillis()): Boolean =
        arriveAt > 0 && now >= arriveAt

    /**
     * 前置提醒时长：火车/航班提前 2 小时，会议提前 30 分钟，快递提前 1 小时。
     */
    fun leadMinutes(): Int = when (kind) {
        TripKind.TRAIN, TripKind.FLIGHT -> 120
        TripKind.MEETING -> 30
        TripKind.EXPRESS -> 60
    }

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

    /** 没有到达时间时的窗口尾部兜底时长 */
    fun tailMs(): Long = when (kind) {
        TripKind.EXPRESS -> 4 * 60 * 60_000L  // 快递派送窗口留 4 小时
        TripKind.MEETING -> 2 * 60 * 60_000L  // 会议默认 2 小时内算进行中
        else -> 3 * 60 * 60_000L                 // 火车/航班发车后 3 小时
    }

    /** 距开始还有多少毫秒（已开始返回 0） */
    fun millisUntilDepart(now: Long = System.currentTimeMillis()): Long =
        (departAt - now).coerceAtLeast(0)
}
