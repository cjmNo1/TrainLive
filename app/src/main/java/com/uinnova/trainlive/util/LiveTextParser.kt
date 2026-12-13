package com.uinnova.trainlive.util

import android.util.Log
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripLiveState
import com.uinnova.trainlive.data.TripStatus
import java.util.Calendar

/**
 * 从「屏幕文字」或「通知文字」中解析行程动态 / 完整行程。
 *
 * 通用设计：不绑定某个 App/交通方式，靠「车次/航班号」格式自动分流：
 *   - 火车：G/D/C/Z/T/S/K + 数字（G1234）
 *   - 飞机：2 位航司代码 + 数字（CA1234 / MU5678 / CZ3101）
 * 火车票、机票共用一套解析与状态机，覆盖智行/12306/航旅纵横/高铁管家等。
 * 全部本地正则，不联网、不依赖 AI。
 */
object LiveTextParser {

    private const val TAG = "LiveTextParser"

    // 车次号：G/D/C/Z/T/S/K + 1~4 位数字（含 S 市郊线）
    private val TRAIN_NO_REGEX = Regex("""\b([GDCZTSK]\d{1,4})\b""", RegexOption.IGNORE_CASE)
    // 航班号：2 位航司代码（可含数字，如 9C、HO）+ 2~4 位数字
    private val FLIGHT_NO_REGEX = Regex("""\b([A-Z]{2}\d{2,4})\b""", RegexOption.IGNORE_CASE)

    // 检票口 / 登机口：检票口A12 / 登机口: 12 / A12检票口 / 登机口C18
    private val GATE_REGEX = Regex(
        """(?:检票口[号]?|登机口|登机门)[:：]?\s*([A-Za-z0-9]{1,5})|([A-Za-z0-9]{1,5})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )
    // 值机柜台
    private val COUNTER_REGEX = Regex("""(?:值机柜台|柜台)[:：]?\s*([A-Za-z0-9]{1,6})""")
    // 行李转盘
    private val BAGGAGE_REGEX = Regex("""(?:行李转盘|转盘)[:：]?\s*([A-Za-z0-9]{1,4})""")

    // 晚点/延误：晚点15分 / 延误约20分钟 / 推迟30分 / 预计延误10分钟
    private val DELAY_REGEX = Regex("""(?:晚点|延误|推迟)\s*约?\s*(\d{1,3})\s*(?:分|分钟)""")
    private val ON_TIME_REGEX = Regex("""(?:正点|准点|正点起飞|正点发车)""")

    // 状态关键词 —— 火车 + 飞机
    private val CHECKING_REGEX = Regex("""开始检票|正在检票|检票中|已开始检票|即将检票|检票口已开""")
    private val BOARDING_REGEX = Regex("""开始登机|正在登机|登机中|即将登机|可以登机|登机口已开""")
    private val CHECKIN_REGEX = Regex("""值机中|开放值机|值机柜台|开始值机|可以值机""")
    private val SECURITY_REGEX = Regex("""已过安检|通过安检|安检完成""")
    private val TAKEOFF_REGEX = Regex("""已起飞|已经起飞|起飞了|航班起飞""")
    private val LANDED_REGEX = Regex("""已落地|已经落地|航班到达|已到达""")
    private val BAGGAGE_STATUS_REGEX = Regex("""行李转盘|行李提取|取行李""")
    private val CANCELLED_REGEX = Regex("""航班取消|列车停运|已取消|取消航班|取消乘车""")
    private val DEPARTED_REGEX = Regex("""已发车|列车已开|已开车|停止检票|已出站""")
    private val WAITING_REGEX = Regex("""候车|待检票|正在候车|候机|正在候机""")

    // —— 完整行程解析用 ——
    private val STATION_PAIR_REGEX = Regex(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场)?\s*(?:→|->|—|－|至|到|发往|开往|飞往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场)?"""
    )
    private val TIME_REGEX = Regex("""(\d{1,2})[:：](\d{2})|(\d{1,2})点(\d{2})分?""")
    private val DATE_REGEX = Regex("""(\d{1,2})[月/-](\d{1,2})[日]?""")
    private val SEAT_REGEX = Regex("""(\d{1,2}\s*车\s*\d{1,3}\s*[A-F]?\s*号?|\d{1,2}[A-F]\s*座?)""")

    /** 识别到的号：火车优先（单字母开头不会被航班双字母正则误吞），再航班；都识别不到返回 null */
    private fun findCode(compact: String): String? =
        TRAIN_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()
            ?: FLIGHT_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()

    private fun isFlight(code: String) = FLIGHT_NO_REGEX.matches(code)

    /**
     * 解析动态状态：屏幕/通知上的文字 → 结构化状态。
     * @return 连车次/航班号都抓不到返回 null
     */
    fun parse(text: String, source: String): TripLiveState? {
        if (text.isBlank()) return null
        val compact = text.replace(Regex("\\s+"), " ")

        val code = findCode(compact) ?: run {
            Log.d(TAG, "未识别车次/航班，跳过: ${compact.take(60)}")
            return null
        }
        val flight = isFlight(code)

        val gateMatch = GATE_REGEX.find(compact)
        val gate = (gateMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: gateMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() })?.uppercase().orEmpty()
        val counter = COUNTER_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()
        val baggage = BAGGAGE_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()

        val delay = DELAY_REGEX.find(compact)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val hasDelayWord = compact.contains("晚点") || compact.contains("延误") || compact.contains("推迟")

        val status = when {
            CANCELLED_REGEX.containsMatchIn(compact) -> TripStatus.CANCELLED
            flight && BAGGAGE_STATUS_REGEX.containsMatchIn(compact) -> TripStatus.BAGGAGE
            flight && LANDED_REGEX.containsMatchIn(compact) -> TripStatus.LANDED
            flight && TAKEOFF_REGEX.containsMatchIn(compact) -> TripStatus.TAKEOFF
            flight && BOARDING_REGEX.containsMatchIn(compact) -> TripStatus.BOARDING
            flight && SECURITY_REGEX.containsMatchIn(compact) -> TripStatus.SECURITY
            flight && (CHECKIN_REGEX.containsMatchIn(compact) || counter.isNotBlank()) -> TripStatus.CHECKIN
            !flight && CHECKING_REGEX.containsMatchIn(compact) -> TripStatus.CHECKING
            !flight && DEPARTED_REGEX.containsMatchIn(compact) -> TripStatus.DEPARTED
            delay > 0 || (hasDelayWord && !ON_TIME_REGEX.containsMatchIn(compact)) -> TripStatus.DELAYED
            WAITING_REGEX.containsMatchIn(compact) -> TripStatus.WAITING
            else -> TripStatus.UPCOMING
        }

        // 附加文案：抓「预计HH:MM」，或登机口/柜台/转盘，或晚点
        val note = when {
            Regex("""预计\s*(\d{1,2}:\d{2})""").find(compact) != null ->
                "预计${Regex("""预计\s*(\d{1,2}:\d{2})""").find(compact)!!.groupValues[1]}"
            flight && baggage.isNotBlank() -> "行李转盘 $baggage"
            flight && counter.isNotBlank() -> "值机柜台 $counter"
            delay > 0 -> "晚点约${delay}分"
            else -> ""
        }

        Log.d(TAG, "解析成功 [$source]: $code gate=$gate delay=$delay status=$status")
        return TripLiveState(
            trainNo = code,
            gate = gate,
            delayMinutes = if (delay > 0) delay else if (hasDelayWord && status == TripStatus.DELAYED) -1 else 0,
            status = status,
            note = note,
            source = source,
        )
    }

    /**
     * 从订单详情页整段文字里解析「完整行程」（号 + 发车时间 + 起终点 + 座位）。
     * 航班和火车通用：靠 findCode 自动判别类型，时间都取「日期+时间」或最近将来时刻。
     */
    fun parseFullTrip(text: String, source: String): Trip? {
        val compact = text.replace(Regex("\\s+"), " ")
        val code = findCode(compact) ?: return null

        val dateM = DATE_REGEX.find(compact)
        val timeM = TIME_REGEX.find(compact) ?: return null
        val hour = (timeM.groupValues[1].ifBlank { timeM.groupValues[3] }).toIntOrNull() ?: return null
        val minute = (timeM.groupValues[2].ifBlank { timeM.groupValues[4] }).toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null

        val cal = Calendar.getInstance()
        if (dateM != null) {
            val month = dateM.groupValues[1].toIntOrNull()
            val day = dateM.groupValues[2].toIntOrNull()
            if (month != null && day != null && month in 1..12 && day in 1..31) {
                cal.set(Calendar.MONTH, month - 1)
                cal.set(Calendar.DAY_OF_MONTH, day)
            }
        }
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (dateM == null && cal.timeInMillis < System.currentTimeMillis()) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        val departAt = cal.timeInMillis

        val stationM = STATION_PAIR_REGEX.find(compact)
        val from = stationM?.groupValues?.get(1)?.trim().orEmpty()
        val to = stationM?.groupValues?.get(2)?.trim().orEmpty()
        val seat = SEAT_REGEX.find(compact)?.groupValues?.get(1)?.trim().orEmpty() ?: ""
        val gate = GATE_REGEX.find(compact)?.let {
            (it.groupValues[1].takeIf { s -> s.isNotBlank() } ?: it.groupValues[2]).uppercase()
        }.orEmpty()

        val syntheticId = -(code + departAt).hashCode().toLong()
        Log.d(TAG, "抓拍完整行程 [$source]: $code $from→$to @$departAt seat=$seat")
        return Trip(
            eventId = syntheticId,
            trainNo = code,
            fromStation = from.ifEmpty { "出发地" },
            toStation = to.ifEmpty { "到达地" },
            departAt = departAt,
            arriveAt = 0L,
            seat = seat,
            gate = gate,
            rawTitle = compact.take(120),
        )
    }
}
