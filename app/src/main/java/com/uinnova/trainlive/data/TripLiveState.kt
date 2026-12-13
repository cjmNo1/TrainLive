package com.uinnova.trainlive.data

/**
 * 行程动态状态 —— 由「无障碍读屏」或「通知监听」抓取，按车次号与日历基础行程关联。
 *
 * 日历给的是死数据（车次、发车时间），这里给的是活数据（检票口、晚点、开始检票）。
 * 两路融合后，实况胶囊就能随状态变色、变文案。
 */
data class TripLiveState(
    /** 关联的车次号，如 G1234 */
    val trainNo: String,
    /** 实时检票口（读屏/通知抓到），如 A12 */
    val gate: String = "",
    /** 晚点分钟数，0 表示准点 */
    val delayMinutes: Int = 0,
    /** 当前状态 */
    val status: TripStatus = TripStatus.UPCOMING,
    /** 附加文案（如「预计14:30发车」） */
    val note: String = "",
    /** 数据来源标注，便于调试：screen / notification */
    val source: String = "",
    /** 最后更新时间 */
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /** 数据是否新鲜（默认 10 分钟内有效），过期则回落日历静态数据 */
    fun isFresh(now: Long = System.currentTimeMillis(), ttlMs: Long = 10 * 60_000L): Boolean =
        now - updatedAt in 0..ttlMs
}

/** 行程状态机 —— 决定胶囊颜色与文案 */
enum class TripStatus(
    val color: String,
    val label: String,
) {
    // —— 通用 ——
    UPCOMING("#FF6D00", "即将出发"), // 橙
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
}
