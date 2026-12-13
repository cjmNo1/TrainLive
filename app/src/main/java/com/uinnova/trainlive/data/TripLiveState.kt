package com.uinnova.trainlive.data

/**
 * 实况动态状态 —— 由「无障碍读屏」或「通知监听」抓取，按票号与基础事件关联。
 *
 * 日历/抓拍给的是死数据（车次、时间），这里给的是活数据（检票口、开始检票、派送中）。
 * 两路融合后，实况胶囊就能随状态变色、变文案。
 */
data class TripLiveState(
    /** 关联的票号：车次 / 航班 / 会议号 / 快递单号 */
    val trainNo: String,
    /** 实时检票口/登机口/会议室/取件码 */
    val gate: String = "",
    /** 晚点/延误分钟数，0 表示准点 */
    val delayMinutes: Int = 0,
    /** 当前状态 */
    val status: TripStatus = TripStatus.UPCOMING,
    /** 附加文案（如「预计14:30发车」「会议主题」） */
    val note: String = "",
    /** 数据来源标注：screen / notification */
    val source: String = "",
    /** 最后更新时间 */
    val updatedAt: Long = System.currentTimeMillis(),
    /** 场景类型，默认 TRAIN 兼容旧数据 */
    val kind: TripKind = TripKind.TRAIN,
) {
    /** 数据是否新鲜（默认 10 分钟内有效），过期则回落静态数据 */
    fun isFresh(now: Long = System.currentTimeMillis(), ttlMs: Long = 10 * 60_000L): Boolean =
        now - updatedAt in 0..ttlMs
}

/** 实况状态机 —— 决定胶囊颜色与文案 */
enum class TripStatus(
    val color: String,
    val label: String,
) {
    // —— 通用 ——
    UPCOMING("#FF6D00", "即将开始"), // 橙
    DELAYED("#C62828", "行程延误"),  // 红
    CANCELLED("#B71C1C", "已取消"),  // 深红

    // —— 火车 ——
    WAITING("#1976D2", "候车中"),    // 蓝
    CHECKING("#2E7D32", "正在检票"),  // 绿
    DEPARTED("#616161", "已发车"),    // 灰
    ARRIVED("#9E9E9E", "已到站"),     // 浅灰

    // —— 飞机 ——
    CHECKIN("#1976D2", "值机中"),     // 蓝
    SECURITY("#0288D1", "已过安检"),  // 浅蓝
    BOARDING("#2E7D32", "正在登机"),  // 绿
    TAKEOFF("#616161", "已起飞"),     // 灰
    LANDED("#7B1FA2", "已落地"),      // 紫
    BAGGAGE("#009688", "行李转盘"),   // 青

    // —— 会议 ——
    MEETING_SOON("#FF6D00", "会议即将开始"), // 橙
    MEETING_ON("#2E7D32", "会议进行中"),     // 绿
    MEETING_END("#9E9E9E", "会议已结束"),    // 浅灰

    // —— 快递 ——
    EXPRESS_PICKED("#1976D2", "已揽收"),     // 蓝
    EXPRESS_TRANSIT("#0288D1", "运输中"),    // 浅蓝
    EXPRESS_DELIVERING("#2E7D32", "派送中"), // 绿
    EXPRESS_DELIVERED("#9E9E9E", "已签收"),  // 浅灰
    ;

    /** 该状态是否代表事件已终结（胶囊应消失） */
    val isFinished: Boolean
        get() = this in setOf(
            ARRIVED, LANDED, BAGGAGE, CANCELLED, MEETING_END, EXPRESS_DELIVERED
        )
}
