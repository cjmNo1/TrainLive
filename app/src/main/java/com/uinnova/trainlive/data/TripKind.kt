package com.uinnova.trainlive.data

/**
 * 实况场景类型 —— 一类事件对应一个独立开关。
 *
 * 火车/航班走「日历 + 读屏 + 通知」；会议走「微信/企微读屏 + 通知」；
 * 快递走「快递 App 通知 + 读屏」。四者可各自开关，互不影响。
 */
enum class TripKind(
    val label: String,
) {
    TRAIN("火车"),
    FLIGHT("航班"),
    MEETING("会议"),
    EXPRESS("快递"),
    ;

    companion object {
        fun from(name: String?): TripKind =
            values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: TRAIN
    }
}
