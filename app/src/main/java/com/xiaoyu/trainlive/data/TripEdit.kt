package com.xiaoyu.trainlive.data

/**
 * 用户对某一趟行程的手动校正。
 *
 * 只在「自动识别错了/没识别出来」时才用：每个字段为「空值」表示不覆盖、继续用识别结果。
 * 这样日历一旦后续补上正确信息，用户没动过的字段仍能自动更新，不会把整趟行程冻住。
 *
 * @param eventId 行程唯一 ID（日历事件 id 或演示/抓拍的负 id）。用 id 而不是车次+时间做 key，
 *                是因为用户可能改的就是开始时间，一改 key 就变、覆盖会丢。
 * @param name     手动校正的演出名称（覆盖解析出的片名）；空 = 不覆盖
 * @param departAt 手动校正的开始时刻（毫秒）；0 = 不覆盖
 * @param arriveAt 手动校正的结束/到达时刻（毫秒）；0 = 不覆盖
 * @param seat     手动校正的座位；空 = 不覆盖
 * @param gate     手动校正的影厅/登机口/检票口；空 = 不覆盖
 */
data class TripEdit(
    val eventId: Long,
    val name: String = "",
    val departAt: Long = 0L,
    val arriveAt: Long = 0L,
    val seat: String = "",
    val gate: String = "",
) {
    fun isEmpty(): Boolean =
        name.isBlank() && departAt <= 0L && arriveAt <= 0L && seat.isBlank() && gate.isBlank()
}
