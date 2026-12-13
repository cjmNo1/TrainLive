package com.uinnova.trainlive.data

/**
 * 实况场景类型 —— 火车 / 航班两类，各自一个独立开关。
 *
 * 两类都走「日历 + 读屏 + 通知」三源融合：from/to 是站点或机场，departAt 是发车/起飞时刻。
 */
enum class TripKind(
    val label: String,
) {
    TRAIN("火车"),
    FLIGHT("航班"),
    ;

    companion object {
        fun from(name: String?): TripKind =
            values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: TRAIN
    }
}
