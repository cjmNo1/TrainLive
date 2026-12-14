package com.xiaoyu.trainlive.util

import android.util.Log
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripStatus
import java.util.Calendar

/**
 * 从「屏幕文字」或「通知文字」中解析实况动态 / 完整事件。
 *
 * 一套解析器按号段格式自动分流两类场景：
 *   - 火车：G/D/C/Z/T/S/K + 数字（G1234）
 *   - 航班：2 位航司代码 + 数字（CA1234 / MU5678）
 *
 * 全部本地正则，不调 AI、零 Key —— 解析过程一次网络请求都没有。
 * （App 唯一的联网是到达时刻缺失时去 12306 查一次时刻表，与这里的解析无关。）
 */
object LiveTextParser {

    private const val TAG = "LiveTextParser"

    /** 永不匹配，正则编译失败时降级用（兼容性兜底，见 TripParser.rx） */
    private val NEVER_MATCH = Regex("\u0000neverseen\u0000")

    /** 编译正则并兜底：某条模式在个别 ROM 上不兼容时只让该规则失效，不让类初始化崩掉 */
    private fun rx(pattern: String, vararg options: RegexOption): Regex = try {
        Regex(pattern, if (options.isEmpty()) emptySet() else options.toSet())
    } catch (t: Throwable) {
        Log.e(TAG, "正则编译失败，已降级为不匹配：$pattern", t)
        NEVER_MATCH
    }

    // —— 交通 ——
    //
    // 边界不用 \b：JVM 的 \b 把汉字也算作单词字符，
    // "…的N398次列车" / "G2561次" 这种中文紧贴车次的写法 \b 根本匹配不上。
    // 改成「前后不是字母数字」的显式边界，中文紧邻也能认。
    // 前缀补齐 N（管内临客）/ L（临客）/ Y（旅游列车）—— 深圳的城际、临客大量用这几个字头。
    private val TRAIN_NO_REGEX =
        rx("""(?<![A-Za-z0-9])([GDCZTSKYNL][0-9]{1,4})(?![0-9])""", RegexOption.IGNORE_CASE)
    private val FLIGHT_NO_REGEX =
        rx("""(?<![A-Za-z0-9])([A-Z]{2}[0-9]{2,4})(?![0-9])""", RegexOption.IGNORE_CASE)

    /** 无字头车次（1461 / 6061 这类普快）：四位纯数字，年份 19xx / 20xx 由 findCode 里排除 */
    private val TRAIN_PURE_NUM_REGEX = rx("""(?<![0-9])([1-9][0-9]{3})(?![0-9])""")

    /** 航班语境词：出现这些词时，「MU5108 … 登机口 C12」里的 C12 不该抢走车次位 */
    private val FLIGHT_CONTEXT_REGEX =
        rx("""航班|登机口|登机门|值机|行李转盘|起飞|落地|航站楼|机票|乘机""")

    // —— 状态 ——
    // 检票口/登机口：先认「登机口 C12」这种前缀式，再认「C12 登机口」后缀式。
    // 后缀式必须排除紧跟在时间后面的数字 —— "08:30 登机口 C12" 里的 30 会被当成登机口
    private val GATE_LABEL_REGEX = rx(
        """(?:检票口|登机口|登机门)[号]?\s*(?::|：)?\s*([A-Za-z0-9]{1,5})""",
        RegexOption.IGNORE_CASE,
    )
    private val GATE_SUFFIX_REGEX = rx(
        """(?<![0-9:：])([A-Za-z0-9]{1,5})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )
    private val COUNTER_REGEX = rx("""(?:值机柜台|柜台)(?::|：)?\s*([A-Za-z0-9]{1,6})""")
    private val BAGGAGE_REGEX = rx("""(?:行李转盘|转盘)(?::|：)?\s*([A-Za-z0-9]{1,4})""")
    private val DELAY_REGEX = rx("""(?:晚点|延误|推迟)\s*约?\s*([0-9]{1,3})\s*(?:分|分钟)""")
    private val ON_TIME_REGEX = rx("""(?:正点|准点|正点起飞|正点发车)""")
    private val CHECKING_REGEX = rx("""开始检票|正在检票|检票中|已开始检票|即将检票|检票口已开""")
    private val BOARDING_REGEX = rx("""开始登机|正在登机|登机中|即将登机|可以登机|登机口已开""")
    private val CHECKIN_REGEX = rx("""值机中|开放值机|值机柜台|开始值机|可以值机""")
    private val SECURITY_REGEX = rx("""已过安检|通过安检|安检完成""")
    private val TAKEOFF_REGEX = rx("""已起飞|已经起飞|起飞了|航班起飞""")
    private val LANDED_REGEX = rx("""已落地|已经落地|航班到达|已到达""")
    private val BAGGAGE_STATUS_REGEX = rx("""行李转盘|行李提取|取行李""")
    private val CANCELLED_REGEX = rx("""航班取消|列车停运|已取消|取消航班|取消乘车|车次停运""")
    private val DEPARTED_REGEX = rx("""已发车|列车已开|已开车|停止检票|已出站""")
    private val WAITING_REGEX = rx("""候车|待检票|正在候车|候机|正在候机""")

    // —— 时间/地点/座位解析 ——
    private val STATION_PAIR_REGEX = rx(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场)?\s*(?:→|->|—|－|至|到|发往|开往|飞往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场)?"""
    )

    /**
     * 12306「本人车票」卡片布局：`07:30 N398 08:09 深圳 12月27日(周日) 东莞东`
     * —— 出发站与到达站之间夹着日期，没有任何箭头或「到」字，
     * STATION_PAIR_REGEX 抓不到，单独补一条「站名 日期 站名」的形态。
     */
    private val STATION_CARD_REGEX = rx(
        """([\u4e00-\u9fa5]{2,8})\s*[0-9]{1,2}月[0-9]{1,2}日(?:[（(][^)）]*[)）])?\s*([\u4e00-\u9fa5]{2,8})"""
    )
    private val TIME_REGEX = rx("""([0-9]{1,2})(?::|：)([0-9]{2})|([0-9]{1,2})点([0-9]{2})分?""")
    private val DATE_REGEX = rx("""([0-9]{1,2})[月/-]([0-9]{1,2})[日]?""")
    private val SEAT_REGEX = rx(
        """([0-9]{1,2}\s*车\s*[0-9]{1,3}\s*[A-F]?\s*号?|[0-9]{1,3}\s*[A-F]\s*座|座位(?:号)?(?::|：)?\s*[^\s,，;；]{2,12})""",
        RegexOption.IGNORE_CASE,
    )

    /** 座位号简写（航班常见）：32A / 12C —— 没有「车」「座」这些字，单独认 */
    private val SEAT_PLAIN_REGEX = rx("""[0-9]{1,3}\s*[A-Fa-f]""")

    /** 识别到的号 + 场景：交通两类 */
    private data class Code(val no: String, val kind: TripKind)

    private fun findCode(compact: String): Code? {
        val train = TRAIN_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()
        val flight = FLIGHT_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()
        // 车次是「单字母+数字」，航班是「两字母+数字」，但登机口号也长成 C12 那样。
        // 文案里有航班语境时优先认航班号，否则 "MU5108 … 登机口 C12" 会被当成 C12 次列车。
        if (flight != null && (train == null || FLIGHT_CONTEXT_REGEX.containsMatchIn(compact))) {
            return Code(flight, TripKind.FLIGHT)
        }
        if (train != null) return Code(train, TripKind.TRAIN)
        // 纯数字车次放最后：航班的「MU5108」里含 5108，先给带字母的规则机会
        TRAIN_PURE_NUM_REGEX.findAll(compact).firstOrNull {
            val v = it.groupValues[1]
            !v.startsWith("19") && !v.startsWith("20")
        }?.groupValues?.get(1)?.let {
            Log.d(TAG, "按纯数字车次识别：$it")
            return Code(it, TripKind.TRAIN)
        }
        return null
    }

    private fun isFlight(code: String) = FLIGHT_NO_REGEX.matches(code)

    /**
     * 解析动态状态：屏幕/通知文字 → 结构化状态。
     * @return 连票号都抓不到返回 null
     */
    fun parse(text: String, source: String): TripLiveState? {
        if (text.isBlank()) return null
        val compact = text.replace(Regex("\\s+"), " ")

        val code = findCode(compact) ?: run {
            Log.d(TAG, "未识别票号，跳过: ${compact.take(60)}")
            return null
        }

        val (status, gate, seat, delay, note) = parseTransport(compact, code)

        Log.d(TAG, "解析成功 [${code.kind}][$source]: ${code.no} status=$status gate=$gate seat=$seat")
        return TripLiveState(
            trainNo = code.no,
            gate = gate,
            seat = seat,
            delayMinutes = delay,
            status = status,
            note = note,
            source = source,
            kind = code.kind,
        )
    }

    /** 火车/航班状态解析 */
    private fun parseTransport(compact: String, code: Code): Parsed {
        val flight = code.kind == TripKind.FLIGHT
        val gate = findGate(compact)
        val counter = COUNTER_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()
        val baggage = BAGGAGE_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()
        val delay = DELAY_REGEX.find(compact)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val hasDelayWord = compact.contains("晚点") || compact.contains("延误") || compact.contains("推迟")
        val seat = extractSeat(compact)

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
        val expectTime = rx("""预计\s*([0-9]{1,2}:[0-9]{2})""").find(compact)?.groupValues?.get(1)
        val note = when {
            expectTime != null -> "预计$expectTime"
            flight && baggage.isNotBlank() -> "行李转盘 $baggage"
            flight && counter.isNotBlank() -> "值机柜台 $counter"
            delay > 0 -> "晚点约${delay}分"
            else -> ""
        }
        return Parsed(status, gate, seat, if (delay > 0) delay else 0, note)
    }

    private data class Parsed(
        val status: TripStatus,
        val gate: String,
        val seat: String,
        val delay: Int,
        val note: String,
    )

    /** 检票口 / 登机口：前缀式优先，拿不到再看后缀式 */
    private fun findGate(compact: String): String =
        (GATE_LABEL_REGEX.find(compact)?.groupValues?.get(1)
            ?: GATE_SUFFIX_REGEX.find(compact)?.groupValues?.get(1))
            ?.uppercase().orEmpty()

    /** 座位号提取：先按「座位:」定位，再按车+座格式全局找 */
    private fun extractSeat(compact: String): String {
        val labeled = rx("""座位(?:号)?(?::|：)?\s*([^\s,，;；]{2,12})""")
            .find(compact)?.groupValues?.get(1)
        return (labeled?.takeIf { SEAT_REGEX.containsMatchIn(it) || SEAT_PLAIN_REGEX.matches(it.trim()) }
            ?: SEAT_REGEX.find(compact)?.groupValues?.get(1))?.trim().orEmpty()
    }

    /** 站名清洗：长句里站名常粘着介词（「您购买的从深圳」）或句尾的「的」（「东莞东的」） */
    private fun cleanStation(raw: String): String {
        var s = raw.trim()
        val cut = s.lastIndexOfAny(charArrayOf('从', '自', '由'))
        if (cut in 0 until s.lastIndex - 1) s = s.substring(cut + 1)
        return s.removeSuffix("的").removeSuffix("站").trim()
    }

    /**
     * 从整段文字解析「完整事件」（号 + 时间 + 地点 + 座位）。
     */
    fun parseFullTrip(text: String, source: String): Trip? {
        val compact = text.replace(Regex("\\s+"), " ")
        val code = findCode(compact) ?: return null

        val timeM = TIME_REGEX.find(compact) ?: return null
        val hour = (timeM.groupValues[1].ifBlank { timeM.groupValues[3] }).toIntOrNull() ?: return null
        val minute = (timeM.groupValues[2].ifBlank { timeM.groupValues[4] }).toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null

        val cal = Calendar.getInstance()
        val dateM = DATE_REGEX.find(compact)
        if (dateM != null) {
            val month = dateM.groupValues[1].toIntOrNull()
            val day = dateM.groupValues[2].toIntOrNull()
            if (month != null && day != null && month in 1..12 && day in 1..31) {
                cal.set(Calendar.MONTH, month - 1)
                cal.set(Calendar.DAY_OF_MONTH, day)
            }
        } else if (compact.contains("明天") || compact.contains("明日")) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (dateM == null && !compact.contains("明天") && !compact.contains("明日")
            && cal.timeInMillis < System.currentTimeMillis()
        ) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        val departAt = cal.timeInMillis

        val stationM = STATION_PAIR_REGEX.find(compact) ?: STATION_CARD_REGEX.find(compact)
        val from = cleanStation(stationM?.groupValues?.get(1).orEmpty())
        val to = cleanStation(stationM?.groupValues?.get(2).orEmpty())
        val seat = extractSeat(compact)
        val gate = findGate(compact)

        val syntheticId = -(code.no + departAt).hashCode().toLong()
        Log.d(TAG, "抓拍完整事件 [${code.kind}][$source]: ${code.no} @$departAt seat=$seat")
        return Trip(
            eventId = syntheticId,
            trainNo = code.no,
            // 抓拍常常读不到站名（页面上只有「出发地」这类标签），留空即可，
            // 交给日历那份补；填占位词反而会盖掉真实站名
            fromStation = from,
            toStation = to,
            departAt = departAt,
            arriveAt = 0L,
            seat = seat,
            gate = gate,
            rawTitle = compact.take(120),
            kind = code.kind,
        )
    }
}
