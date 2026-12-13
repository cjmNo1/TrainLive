package com.uinnova.trainlive.util

import android.util.Log
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripKind

/**
 * 把 12306「添加到日历」写入的日历事件解析成 [Trip]。
 *
 * 12306 写入的标题/描述格式不固定（不同版本、不同手机略有差异），
 * 因此这里采用「多正则 + 逐段兜底」策略：能从标题拿就拿，拿不到再从描述拿，
 * 关键字段（车次、发车时间）拿不到就丢弃该事件，避免误报。
 */
object TripParser {

    private const val TAG = "TripParser"

    // 车次号：G/D/C/Z/T/K/S + 1~4 位数字（火车）
    private val TRAIN_NO_REGEX = Regex("""\b([GDCZTSK]\d{1,4})\b""", RegexOption.IGNORE_CASE)
    // 航班号：2 位字母航司代码 + 2~4 位数字（CA1234 / MU5678 / CZ3101）
    private val FLIGHT_NO_REGEX = Regex("""\b([A-Z]{2}\d{2,4})\b""", RegexOption.IGNORE_CASE)

    // 站名/机场对：A → B / A-B / A至B / A飞往B / 北京首都→上海浦东
    private val STATION_PAIR_REGEX = Regex(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场|国际机场)?\s*(?:→|->|—|－|-|至|到|飞往|开往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场|国际机场)?"""
    )

    // 座位号：覆盖多种票面写法
    //  08车12A号 / 08车012A号 / 8车12A / 二等座08车12A号 / 03车07A / 12A座
    //  部分日历把座位写成「座位号：08车12A」或「座位 08车12A号」
    private val SEAT_REGEX = Regex(
        """(\d{1,2}\s*车\s*\d{1,3}\s*[A-F]?\s*号?|\d{1,3}\s*[A-F]\s*座)""",
        RegexOption.IGNORE_CASE,
    )

    // 检票口：检票口A12 / A12检票口 / 检票口: 12
    private val GATE_REGEX = Regex(
        """(?:检票口[:：]?\s*)([A-Za-z0-9]{1,4})|([A-Za-z0-9]{1,4})\s*检票口""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * @param eventId 日历事件 ID
     * @param title 事件标题
     * @param description 事件描述
     * @param location 事件地点
     * @param begin 开始时间（发车），毫秒
     * @param end 结束时间（到达），毫秒，0 表示无
     */
    fun parse(
        eventId: Long,
        title: String?,
        description: String?,
        location: String?,
        begin: Long,
        end: Long,
    ): Trip? {
        val allText = listOfNotNull(title, description, location).joinToString(" ")

        // 车次优先于航班号：火车正则用单字母、航班用双字母，G1234 只会命中火车
        val trainNo: String? = TRAIN_NO_REGEX.find(allText)?.groupValues?.get(1)
            ?: FLIGHT_NO_REGEX.find(allText)?.groupValues?.get(1)
        if (trainNo == null) {
            Log.d(TAG, "跳过事件 $eventId：未识别到车次/航班 ($title)")
            return null
        }
        val kind = if (FLIGHT_NO_REGEX.matches(trainNo)) TripKind.FLIGHT else TripKind.TRAIN

        // 时间：必须有开始时间
        if (begin <= 0) {
            Log.d(TAG, "跳过事件 $eventId：无发车时间")
            return null
        }

        // 站名对
        val stationMatch = STATION_PAIR_REGEX.find(allText)
        val from = stationMatch?.groupValues?.get(1)?.trim().orEmpty()
        val to = stationMatch?.groupValues?.get(2)?.trim().orEmpty()

        // 座位、检票口
        val seat = extractSeat(allText)
        val gateMatch = GATE_REGEX.find(allText)
        val gate = (gateMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: gateMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() })?.trim().orEmpty()

        Log.d(TAG, "解析成功: $trainNo $from→$to begin=$begin seat=$seat gate=$gate")
        return Trip(
            eventId = eventId,
            trainNo = trainNo.uppercase(),
            fromStation = from.ifEmpty { "出发站" },
            toStation = to.ifEmpty { "到达站" },
            departAt = begin,
            arriveAt = end,
            seat = seat,
            gate = gate,
            rawTitle = title.orEmpty(),
            kind = kind,
        )
    }

    /** 座位号提取：先按「座位[:：]?」定位，找不到再全局找车+座格式 */
    fun extractSeat(text: String): String {
        val labeled = Regex("""座位(?:号)?[:：]?\s*([^\s,，;；]{2,12})""")
            .find(text)?.groupValues?.get(1)
        val candidate = labeled?.takeIf { SEAT_REGEX.containsMatchIn(it) }
            ?: SEAT_REGEX.find(text)?.groupValues?.get(1)
        return candidate?.trim().orEmpty()
    }
}
