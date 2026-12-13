package com.uinnova.trainlive.data

/**
 * 实况动态状态 —— 由「无障碍读屏」或「通知监听」抓取，按票号与基础事件关联。
 *
 * 日历/抓拍给的是死数据（车次、时间、座位），这里给的是活数据（检票口、开始检票、晚点）。
 * 两路融合后，实况胶囊就能随状态变色、变文案。
 */
data class TripLiveState(
    /** 关联的票号：车次 / 航班 */
    val trainNo: String,
    /** 实时检票口/登机口 */
    val gate: String = "",
    /** 抓到的座位号（订单页/通知里有则更新静态票面座位） */
    val seat: String = "",
    /** 晚点/延误分钟数，0 表示准点 */
    val delayMinutes: Int = 0,
    /** 当前状态 */
    val status: TripStatus = TripStatus.UPCOMING,
    /** 附加文案（如「预计14:30发车」） */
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
    UPCOMING("#F08000", "即将开始"), // 橙
    DELAYED("#E5484D", "行程延误"),  // 红
    CANCELLED("#B42318", "已取消"),  // 深红

    // —— 火车 ——
    WAITING("#2C6BF2", "候车中"),    // 品牌蓝
    CHECKING("#12A150", "正在检票"),  // 绿
    DEPARTED("#5A6068", "已发车"),    // 墨灰
    ARRIVED("#8C929B", "已到站"),     // 浅灰

    // —— 飞机 ——
    CHECKIN("#2C6BF2", "值机中"),     // 品牌蓝
    SECURITY("#0E8FB8", "已过安检"),  // 青蓝
    BOARDING("#12A150", "正在登机"),  // 绿
    TAKEOFF("#5A6068", "已起飞"),     // 墨灰
    LANDED("#7B3FE4", "已落地"),      // 紫
    BAGGAGE("#0D9488", "行李转盘"),   // 青
    ;

    /** 该状态是否代表事件已终结（胶囊应消失） */
    val isFinished: Boolean
        get() = this in setOf(ARRIVED, LANDED, BAGGAGE, CANCELLED)
}
