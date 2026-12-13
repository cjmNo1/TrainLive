package com.xiaoyu.trainlive.data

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
    // 配色原则（v1.11.0）：**每个状态一个色相**，不再同一色系深浅区分。
    // 之前「运行中」墨灰与「已到站」浅灰只差一档明度，锁屏上几乎看不出
    // 状态已经结束；而「待发车」的橙又和「晚点」的橙红太近，容易把正常
    // 候车误读成延误。现在：暖橙=待发、蓝=候车/值机、绿=检票/登机、
    // 靛紫=在路上、琥珀=晚点、红=临近、绿松石=完成（到站是好事，不该变灰）。

    // —— 通用 ——
    UPCOMING("#FF8A3D", "即将开始"), // 暖橙：还没出发，等待中
    DELAYED("#FFB020", "行程延误"),  // 琥珀：有变化但不算紧急
    CANCELLED("#B42318", "已取消"),  // 深红：终止

    // —— 火车 ——
    WAITING("#3F7BFF", "候车中"),    // 蓝：已到站候车
    CHECKING("#22C55E", "正在检票"),  // 绿：该动了
    DEPARTED("#6C5CE7", "已发车"),    // 靛紫：在路上
    ARRIVED("#00C2A8", "已到站"),     // 绿松石：完成（原浅灰，与运行中撞色）

    // —— 飞机 ——
    CHECKIN("#4F86FF", "值机中"),     // 蓝
    SECURITY("#00B8D9", "已过安检"),  // 青
    BOARDING("#22C55E", "正在登机"),  // 绿
    TAKEOFF("#8B5CF6", "已起飞"),     // 紫
    LANDED("#00C2A8", "已落地"),      // 绿松石：完成
    BAGGAGE("#F59E0B", "行李转盘"),   // 琥珀：最后一步
    ;

    /** 该状态是否代表事件已终结（胶囊应消失） */
    val isFinished: Boolean
        get() = this in setOf(ARRIVED, LANDED, BAGGAGE, CANCELLED)
}
