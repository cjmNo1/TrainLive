package com.xiaoyu.trainlive.util

import android.util.Log
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind

/**
 * 把 12306 / 智行「添加到日历」写入的日历事件解析成 [Trip]。
 *
 * 各版本、各渠道写入的标题/描述格式差异很大，甚至座位号可能只写在
 * 日历的「扩展属性(ExtendedProperties)」里，因此这里采用「多正则 + 逐段兜底」：
 * 先拼所有可见文本（标题 + 描述 + 地点 + 扩展属性），再逐字段提取。
 */
object TripParser {

    private const val TAG = "TripParser"

    /**
     * 永不可能匹配的正则，正则编译失败时用它降级。
     *
     * 这是 1.7.2 闪退的教训：这些 Regex 是 object 的静态字段，只要有一条在当前
     * ROM 的正则引擎上编译不过，整个类初始化就失败，抛 **ExceptionInInitializerError**
     * —— 它是 Error 不是 Exception，外层按 Exception 兜不住，App 直接闪退。
     * 现在所有模式统一走 [rx]，失败只让该条规则失效，绝不影响启动。
     */
    private val NEVER_MATCH = Regex("\u0000neverseen\u0000")

    /** 编译正则并兜底，任何异常都不向外抛 */
    private fun rx(pattern: String, vararg options: RegexOption): Regex = try {
        Regex(pattern, if (options.isEmpty()) emptySet() else options.toSet())
    } catch (t: Throwable) {
        Log.e(TAG, "正则编译失败，已降级为不匹配：$pattern", t)
        NEVER_MATCH
    }

    // 车次号：G/D/C/Z/T/K/S/L/Y/N/A/V/X + 1~4 位数字（火车）
    //
    // 1.17.1 补上 N / L / Y / A：12306 的管内、临客、旅游、按需车次都在这几个字头里，
    // 「N398次列车」以前一条正则都吃不到，整趟行程直接被丢掉。
    // 2.4.6 按 2026 版《列车车次编排规定》补上 V / X：
    //   11-25 第一批普速改革（原 T→N、原 K / 无字头数字→V，如 K285→V25、1461→V6061，
    //   呼和浩特-包头 V691 即属此类），12-28 第二批动车改革并新增 X 字头（350km/h 以上复兴号）。
    //   缺 V 会导致改革后的新车次整条日历事件被跳过 —— 日历里有票、App 却识别不出。
    // 纯数字的普快（1461 次）另走 TRAIN_NO_CN_REGEX —— 裸 4 位数字太容易误伤日期，必须靠「次」字锚定。
    // 边界不用 \b：JVM 把汉字也算单词字符，「…的V691次列车」这种中文紧贴写法 \b 匹配不上，
    // 改成「前后不是字母数字」的显式边界，与 LiveTextParser 一致。
    private val TRAIN_NO_REGEX =
        rx("""(?<![A-Za-z0-9])([GDCZTSKYLNAVX][0-9]{1,4})(?![0-9])""", RegexOption.IGNORE_CASE)
    // 「1461次」「1462次列车」这种不带字母的普快
    private val TRAIN_NO_CN_REGEX = rx("""(?:^|[^0-9A-Za-z])([GDCZTSKYLNAVX]?[0-9]{4})\s*次""")
    // 航班号：2 位字母航司代码 + 2~4 位数字（CA1234 / MU5678 / CZ3101）
    private val FLIGHT_NO_REGEX =
        rx("""(?<![A-Za-z0-9])([A-Z]{2}[0-9]{2,4})(?![0-9])""", RegexOption.IGNORE_CASE)
    /** 航班专属字眼：用来分辨「T2」到底是航站楼还是 T 字头车次 */
    private val FLIGHT_HINT_REGEX = rx(
        """航班|机场|航站楼|登机|值机|起飞|落地|航空|承运""", RegexOption.IGNORE_CASE,
    )

    // 站名/机场对：A → B / A-B / A至B / A飞往B / 北京首都→上海浦东
    private val STATION_PAIR_REGEX = rx(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场|国际机场)?\s*(?:→|->|—|－|-|至|到|飞往|开往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场|国际机场)?"""
    )
    /**
     * 12306「添加到日历」的描述句式：
     *   「您购买的从深圳开往东莞东的N398次列车，将于07:30分准时发车[铁路12306]」
     *
     * 必须先按「从…开往…」取，再退回 [STATION_PAIR_REGEX]：后者是贪婪的，
     * 在这句话上会把出发站取成「您购买的从深圳」、到达站取成「东莞东的」。
     */
    private val FROM_TO_REGEX = rx(
        """(?:从|由)\s*([\u4e00-\u9fa5]{2,8}?)\s*(?:开往|发往|飞往|前往|至)\s*([\u4e00-\u9fa5]{2,8})"""
    )
    /**
     * 描述里写死的发车时刻：「将于07:30分准时发车」。
     *
     * 12306 写进日历的是「提前 N 小时」的提醒日程：DTSTART 是提醒时刻、DTEND 才是发车时刻
     * （本例 03:30–07:30，真发车 07:30）。只认 DTSTART 会让整趟车早 4 小时。
     */
    private val DEPART_CLOCK_REGEX = rx(
        """([01]?[0-9]|2[0-3])(?::|：)([0-5][0-9])\s*分?\s*(?:准时)?(?:发车|开车|出发)"""
    )

    // —— 电影 / 演出 ——
    // 只在没有车次号、航班号时才认这些词，避免火车行程描述里提一句「看演出」被误判
    private val SHOW_HINT_REGEX = rx(
        """电影|影票|观影|演唱会|音乐会|话剧|舞台剧|音乐剧|歌剧|越剧|京剧|豫剧|评剧|黄梅戏|曲剧|潮剧|粤剧|晋剧|川剧|婺剧|淮剧|梆子|戏曲|戏剧|剧场|演出|脱口秀|相声|Livehouse""",
        RegexOption.IGNORE_CASE,
    )
    /**
     * 演出时长：「演出时长约120分钟」「时长约2小时」。
     * 大麦日历提醒的 DTEND 常是 1 小时占位，真实散场要靠这一句补。
     */
    private val SHOW_DURATION_REGEX = rx(
        """(?:演出)?时长\s*约?\s*([0-9]{1,3})\s*(分钟|小时|分|时)""",
    )
    /** 影厅：3号厅 / 12厅 / IMAX厅 / VIP厅 */
    private val HALL_REGEX = rx(
        """([0-9]{1,2}\s*号?\s*(?:影厅|厅)|IMAX\s*厅|VIP\s*厅|激光厅)""",
        RegexOption.IGNORE_CASE,
    )
    /** 场馆：万达影城 / 国家大剧院 / XX演艺中心 */
    private val VENUE_REGEX = rx(
        """([\u4e00-\u9fa5]{2,12}(?:影城|影院|剧院|剧场|音乐厅|演艺中心|体育馆|展览馆))""",
    )
    /** 排座：8排12座 / 8排12号 / 8排12（火车那套「08车12A号」不适用于影厅） */
    private val ROW_SEAT_REGEX = rx("""([0-9]{1,2})\s*排\s*([0-9]{1,3})\s*(?:座|号)?""")
    /** 大麦常见的「座位：8排12座」之外的写法：12排8座 / 12排 8号 / 池座 12排8号 */
    private val ROW_SEAT_LOOSE_REGEX = rx("""([0-9]{1,2})\s*排\s*[号座]?\s*([0-9]{1,3})""")
    /** 片名前缀：「电影《封神》」「演出：XXX」「越剧《红楼梦》」 */
    private val TITLE_PREFIX_REGEX = rx(
        """^(?:电影|观影|演出|演唱会|音乐会|话剧|舞台剧|音乐剧|越剧|京剧|豫剧|评剧|黄梅戏|戏曲|戏剧|脱口秀|相声)\s*[：:·\-—]?\s*""",
    )
    /** 「21:40 散场」这类明确结束时刻 */
    private val SHOW_END_REGEX = rx(
        """(?:散场|终场|结束)\s*(?:时间)?\s*(?::|：)?[^0-9]{0,6}?([01]?[0-9]|2[0-3])(?::|：)([0-5][0-9])""",
    )

    /**
     * 带车厢的座位：08车12A号 / 02车厢05F / 加1车12A / 12车12A号
     * 分组：1=车厢号（可能带「加」），2=排号，3=座号字母
     */
    private val CAR_SEAT_REGEX = rx(
        """(加?[0-9]{1,2})\s*车(?:厢)?\s*([0-9]{1,3})\s*([A-Fa-f])\s*号?""",
        RegexOption.IGNORE_CASE,
    )

    /** 裸座位：12A座 / 12A号 / 05F号（必须带「座」或「号」，否则太容易误判） */
    private val BARE_SEAT_REGEX = rx(
        """(?:^|[^0-9A-Za-z])([0-9]{1,3})\s*([A-Fa-f])\s*(?:座|号)""",
        RegexOption.IGNORE_CASE,
    )

    /** 「座位：xxx」「座位号 xxx」标签后的内容 */
    private val SEAT_LABEL_REGEX = rx(
        """座\s*位\s*(?:号|编码)?\s*(?::|：)?\s*([^\s,，;；、|]{2,12})""",
    )

    /** 卧铺/铺位：08车12号下铺 / 5车12号中铺 */
    private val BERTH_SEAT_REGEX = rx(
        """(加?[0-9]{1,2})\s*车(?:厢)?\s*([0-9]{1,3})\s*号?\s*(上铺|中铺|下铺|上|中|下)""",
    )

    /**
     * 纯数字座位号：16车厢059号 / 16车059号（普速硬座、无座车的具体座位号）。
     * 智行「行程提醒」写成「16车厢059号」，座位是纯数字而非 05F 这种字母座号；
     * 旧版只认 [A-F] 字母座号，导致 V691 这类普速票整段座位解析不出、卡片显示「待确认」。
     * 分组：1=车厢号，2=座位数字
     */
    private val CAR_SEAT_NUM_REGEX = rx(
        """(加?[0-9]{1,2})\s*车(?:厢)?\s*([0-9]{1,3})\s*号""",
    )

    // 检票口：检票口A12 / A12检票口 / 检票口: 12 / 6检票口
    private val GATE_REGEX = rx(
        """(?:检票口|登机口|登机门)(?::|：)?\s*([A-Za-z0-9]{1,4})|([A-Za-z0-9]{1,4})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 夹带楼层 / 候车室描述的中文检票口（智行「行程提醒」常见写法）：
     *   「检票口一层候车室12号口」→ 12
     *   「检票口一层1号检票口」→ 1
     *   「检票口: 一层1号检票口」→ 1
     * 用 [^0-9A-Za-z]{0,8} 跳过「一层 / 候车室 / 冒号」这类占位中文，
     * 抓紧邻「号口 / 号检票口 / 检票口」的编号。作为 [GATE_REGEX] 之后的兜底，不覆盖原有行为。
     */
    private val GATE_ZH_REGEX = rx(
        """(?:检票口|登机口|登机门)[^0-9A-Za-z]{0,8}([0-9]{1,3})\s*号?\s*(?:检票口|登机口|口)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 带标签的到达时刻。12306 写进日历的文案有几种：
     *   「到达时间：17:03」「到达：包头 17:03」「17:03 抵达包头」
     * 标签和时间之间可能夹着站名，所以用 [^0-9]{0,8} 放宽。
     *
     * 注意：不用 `[:：]`、`\d`、前后瞻这些写法 —— 见 [rx] 上面的说明，
     * 某些 ROM 的正则引擎对字符类里的冒号 + 数字类会抛「Incorrect Unicode property」。
     */
    private val ARRIVE_LABEL_REGEX = rx(
        """(?:到达|到站|抵达|落地|终到|到)\s*(?:时间)?\s*(?::|：)?[^0-9]{0,8}?([01]?[0-9]|2[0-3])(?::|：)([0-5][0-9])""",
    )

    /**
     * 任意 HH:mm，用于「描述里只写了 13:02 → 17:03」这种没有标签的格式。
     * 边界（前后不能紧挨数字/冒号）在代码里判断，不用前后瞻。
     */
    private val CLOCK_REGEX = rx("""([01]?[0-9]|2[0-3])(?::|：)([0-5][0-9])""")

    private const val DAY_MS = 24 * 60 * 60_000L

    /**
     * 「添加到日历」写入的事件时长通常是**固定占位值**（常见就是 1 小时），
     * 跟真实车程无关：G2483 北京北 13:02 → 包头 17:03，日历里却是 13:02–14:02。
     * 落在这一段区间里的时长直接视为不可信。
     */
    private const val PLACEHOLDER_MIN = 55 * 60_000L
    private const val PLACEHOLDER_MAX = 65 * 60_000L

    /**
     * @param eventId 日历事件 ID
     * @param title 事件标题
     * @param description 事件描述
     * @param location 事件地点
     * @param begin 开始时间（发车），毫秒
     * @param end 结束时间（到达），毫秒，0 表示无
     * @param extra 附加文本（日历扩展属性等，可能写着座位号）
     */
    fun parse(
        eventId: Long,
        title: String?,
        description: String?,
        location: String?,
        begin: Long,
        end: Long,
        extra: String? = null,
    ): Trip? {
        // 解析失败（任何意外格式）都不该让调用方崩：读日历是在 App 启动路径上的
        try {
        val allText = listOfNotNull(title, description, location, extra)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")

        // 电影/演出先判：这类日历事件里没有车次号，靠关键词识别。
        // 且必须先于车次/航班判断 —— 演出标题里若恰好出现「G2483」之类的串，
        // 也应该按演出处理（场馆、影厅、排座那套解析和火车完全不同）。
        // 车次 / 航班号。顺序有讲究：
        //  - 「MU2451 首都T2-虹桥T2」里的 T2 同时长得像 T 字头车次，若先跑车次正则，
        //    这趟航班会被当成火车 T2。所以有航班号、且车次候选短得可疑（≤3 位）或文本里
        //    出现「航班 / 登机 / 航站楼」时，优先认航班。
        //  - 「N398次列车」这类管内 / 临客走 TRAIN_NO_REGEX；纯数字普快（1461 次）
        //    走带「次」字锚定的第二条 —— 裸 4 位数字太容易误伤日期。
        val flightNo = FLIGHT_NO_REGEX.find(allText)?.groupValues?.get(1)
        val trainHit = TRAIN_NO_REGEX.find(allText)?.groupValues?.get(1)
            ?: TRAIN_NO_CN_REGEX.find(allText)?.groupValues?.get(1)
        val flightWins = flightNo != null &&
            (FLIGHT_HINT_REGEX.containsMatchIn(allText) || (trainHit?.length ?: 9) <= 3)
        val trainNo: String? = when {
            flightWins -> flightNo
            trainHit != null -> trainHit
            else -> flightNo
        }
        if (trainNo == null && SHOW_HINT_REGEX.containsMatchIn(allText)) {
            return parseShow(eventId, title, location, begin, end, allText)
        }
        if (trainNo == null) {
            Log.d(TAG, "跳过事件 $eventId：未识别到车次/航班 ($title / ${allText.take(120)})")
            return null
        }
        val kind = if (FLIGHT_NO_REGEX.matches(trainNo)) TripKind.FLIGHT else TripKind.TRAIN

        // 时间：必须有开始时间
        if (begin <= 0) {
            Log.d(TAG, "跳过事件 $eventId：无发车时间")
            return null
        }

        // 站名对：「从 A 开往 B」优先，退回通用连接词写法，最后清洗掉虚词
        val fromTo = FROM_TO_REGEX.find(allText)
        val stationMatch = if (fromTo == null) STATION_PAIR_REGEX.find(allText) else null
        val from = cleanStation(fromTo?.groupValues?.get(1) ?: stationMatch?.groupValues?.get(1))
        val to = cleanStation(fromTo?.groupValues?.get(2) ?: stationMatch?.groupValues?.get(2))

        // 发车时刻：12306 写进日历的是「提前 N 小时」的提醒日程
        // （DTSTART=03:30 提醒时刻，DTEND=07:30 真发车），只认 DTSTART 会早整整 4 小时。
        // 描述里明写「07:30分准时发车」时以描述为准；正好对上 DTEND 就直接用 DTEND（自带日期）。
        val descDepart = DEPART_CLOCK_REGEX.find(allText)?.let { m ->
            clockAt(begin, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        } ?: 0L
        val departAt = when {
            descDepart <= 0 -> begin
            sameHourMinute(descDepart, end) -> end
            descDepart < begin - 12 * 60 * 60_000L -> descDepart + DAY_MS
            else -> descDepart
        }

        // 座位、检票口
        val seat = extractSeat(allText)
        val gateMatch = GATE_REGEX.find(allText)
        val gate = (gateMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: gateMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() }
            ?: GATE_ZH_REGEX.find(allText)?.groupValues?.get(1)?.takeIf { it.isNotBlank() })?.trim().orEmpty()

        if (seat.isBlank()) {
            // 方便排查：把原文打出来（截断），确认日历里到底写没写座位
            Log.d(TAG, "事件 $eventId 未解析到座位，原文：${allText.take(160)}")
        }

        // 到达时间三路取：
        //  1. 文本里带标签的时刻（「到达：包头 17:03」）—— 最可信
        //  2. 日历 DTEND —— 只在不是「1 小时占位」时才用
        //  3. 占位时退回文本里任意晚于发车的 HH:mm（排除与占位值相同的那个）
        //
        // 占位判断必须用原始的 DTSTART→DTEND 跨度：发车时刻被改到 DTEND 之后，
        // end - departAt 会变成 0，拿它判断就永远「不是占位」。
        val rawSpan = end - begin
        val labeledArrive = extractLabeledArrive(allText, departAt)
        val clockArrive = extractClockAfter(allText, departAt)
        val placeholder = rawSpan in PLACEHOLDER_MIN..PLACEHOLDER_MAX
        val arriveAt = when {
            labeledArrive > 0 -> labeledArrive
            placeholder ->
                if (clockArrive > 0 && !sameMinute(clockArrive, end)) clockArrive else 0L
            end > departAt + 5 * 60_000L -> end
            else -> 0L
        }

        Log.d(
            TAG,
            "解析成功: $trainNo $from→$to begin=$begin depart=$departAt end=$end " +
                "arrive=$arriveAt seat=$seat gate=$gate",
        )
        return Trip(
            eventId = eventId,
            trainNo = trainNo.uppercase(),
            // 解析不到就留空（卡片会显示「—」）。以前填「出发站」，结果被当成真实站名展示
            fromStation = from,
            toStation = to,
            departAt = departAt,
            arriveAt = arriveAt,
            seat = seat,
            gate = gate,
            rawTitle = title.orEmpty(),
            kind = kind,
        )
        } catch (e: Throwable) {
            Log.e(TAG, "解析事件 $eventId 失败: ${e.javaClass.simpleName}: ${e.message}", e)
            return null
        }
    }

    /**
     * 电影票 / 演出票的解析。
     *
     * 与车票不同的地方：标题是片名而不是车次号，地点是影院/场馆而不是车站，
     * 座位是「8排12座」而不是「08车12A号」，结束时刻是散场而不是到站。
     * 日历事件里的 DTEND 对演出票通常是准的（购票时就知道时长），直接使用。
     */
    private fun parseShow(
        eventId: Long,
        title: String?,
        location: String?,
        begin: Long,
        end: Long,
        allText: String,
    ): Trip? {
        if (begin <= 0) {
            Log.d(TAG, "跳过演出事件 $eventId：无开场时间")
            return null
        }
        return try {
        // 片名：去掉「电影：」「《》」「票」这些包装，超长的截断，
        // 卡片标题行只有一小块地方，放不下完整的演出全名。
        val name = TITLE_PREFIX_REGEX.replace(title?.trim().orEmpty(), "")
            .replace(rx("""票\s*$"""), "")
            .trim()
            .trim('《', '》', ' ', '-', '—', ':', '：')
            .take(14)
            .ifBlank { "电影演出" }
        val venue = location?.takeIf { it.isNotBlank() }?.trim()
            ?: VENUE_REGEX.find(allText)?.groupValues?.get(1)?.trim().orEmpty()
        val hall = HALL_REGEX.find(allText)?.groupValues?.get(1)
            ?.replace(rx("""\s+"""), "")?.trim().orEmpty()
        // 座位：大麦/猫眼写「8排12座 / 12排8号」这类排座，老版只认「X排X座」。
        // 两级排座正则都试过，再退回火车那套 seat 提取（万一是扩展属性里的写法）。
        val rowSeat = (ROW_SEAT_REGEX.find(allText) ?: ROW_SEAT_LOOSE_REGEX.find(allText))?.let { m ->
            "${m.groupValues[1]}排${m.groupValues[2]}座"
        }.orEmpty()
        val seat = rowSeat.ifBlank { extractSeat(allText) }

        // 结束时刻，按可信度：
        //  1. 文本明写「21:40 散场」—— 最准
        //  2. 文本写「演出时长约 150 分钟」—— 用开场 + 时长算
        //  3. 日历 DTEND —— 但 1 小时占位（和 12306 同款）不可信，直接丢弃
        //
        // 大麦「添加到日历」是在想看/提醒阶段生成的，DTEND 常常就是 1 小时占位，
        // 拿它当散场时间会演出刚开始就显示「即将散场」。所以占位一律不采信。
        val labeled = SHOW_END_REGEX.find(allText)?.let { m ->
            clockAt(begin, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        } ?: 0L
        val durationEnd = SHOW_DURATION_REGEX.find(allText)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: 0
            val minutes = if (m.groupValues[2].startsWith("小")) n * 60L else n.toLong()
            if (minutes in 30L..300L) begin + minutes * 60_000L else 0L
        } ?: 0L
        val span = end - begin
        val placeholder = span in PLACEHOLDER_MIN..PLACEHOLDER_MAX
        val endAt = when {
            labeled > begin + 15 * 60_000L -> labeled
            durationEnd > begin -> durationEnd
            !placeholder && span in 30 * 60_000L..5 * 60 * 60_000L -> end
            else -> 0L
        }
        Log.d(
            TAG,
            "解析演出成功: $name $venue $hall begin=$begin end=$endAt seat=$seat",
        )
        Trip(
            eventId = eventId,
            trainNo = name,
            fromStation = venue,
            toStation = "散场",
            departAt = begin,
            arriveAt = endAt,
            seat = seat,
            gate = hall,
            rawTitle = title.orEmpty(),
            kind = TripKind.SHOW,
        )
        } catch (e: Throwable) {
            Log.e(TAG, "解析演出事件 $eventId 失败: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
    }

    /** 文本里明确标注的到达时刻（带「到达 / 抵达 / 到站」等字样） */
    private fun extractLabeledArrive(text: String, departAt: Long): Long {
        val m = ARRIVE_LABEL_REGEX.find(text) ?: return 0L
        val t = clockAt(departAt, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        return when {
            t > departAt + 5 * 60_000L -> t
            t < departAt - 12 * 60 * 60_000L -> t + DAY_MS // 跨零点的次日到达
            else -> 0L
        }
    }

    /**
     * 文本里任意晚于发车的 HH:mm，取最早的一个。
     *
     * 边界在这里手动判断：前后不能紧挨数字或冒号，否则会把
     * 「12:30:45」「2026-12-13 13:02」里的片段、或「13:02 13:03」的后半段算错。
     */
    private fun extractClockAfter(text: String, departAt: Long): Long =
        CLOCK_REGEX.findAll(text)
            .filter { m -> isStandaloneClock(text, m.range.first, m.range.last) }
            .map { clockAt(departAt, it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
            .map { resolveDay(departAt, it) }
            .filter { it > 0L }
            .minOrNull() ?: 0L

    /** 这个匹配是不是一个独立的时刻（而不是更长串里的一截） */
    private fun isStandaloneClock(text: String, start: Int, end: Int): Boolean {
        if (start > 0) {
            val c = text[start - 1]
            if (c.isDigit() || c == ':' || c == '：') return false
        }
        if (end + 1 < text.length) {
            val c = text[end + 1]
            if (c.isDigit() || c == ':' || c == '：') return false
        }
        return true
    }

    /** 两个时刻是否落在同一分钟（用于识别「文本里的时间就是那个 1 小时占位值」） */
    private fun sameMinute(a: Long, b: Long): Boolean =
        a / 60_000L == b / 60_000L

    /** 两个时刻的「时:分」是否一致（日期允许不同，用来判断描述里的发车时刻是否就是 DTEND） */
    private fun sameHourMinute(a: Long, b: Long): Boolean {
        val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
        val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(java.util.Calendar.HOUR_OF_DAY) == cb.get(java.util.Calendar.HOUR_OF_DAY) &&
            ca.get(java.util.Calendar.MINUTE) == cb.get(java.util.Calendar.MINUTE)
    }

    /**
     * 站名清洗。
     *
     * 12306 的句子是「您购买的从深圳开往东莞东的N398次列车」，贪婪的站点正则会把
     * 「您购买的从深圳」「东莞东的」整段吞进去——清洗一次，卡片上才不会出现这种句子。
     */
    private val STATION_NOISE_HEAD =
        rx("""^(?:您|我|本人)?(?:已)?(?:购买的|预订的|订购的)?(?:从|由|自)?\s*""")
    private val STATION_NOISE_TAIL = rx("""(?:的|站|机场|航站楼)$""")

    private fun cleanStation(raw: String?): String = raw.orEmpty().trim()
        .replace(STATION_NOISE_HEAD, "")
        .replace(STATION_NOISE_TAIL, "")
        .trim()

    /** 把「时:分」贴到发车那天的日期上 */
    private fun clockAt(departAt: Long, hour: Int, minute: Int): Long {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = departAt
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
        cal.set(java.util.Calendar.MINUTE, minute)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * 判断这个时刻是哪一天：
     *  - 晚于发车 → 就是当天
     *  - 比发车早了 12 小时以上（23:50 发车、01:20 到）→ 次日
     *  - 其余（比发车早一点点，多为「12:50 开始检票」这类噪音）→ 丢弃
     */
    private fun resolveDay(departAt: Long, t: Long): Long = when {
        t > departAt + 5 * 60_000L -> t
        t < departAt - 12 * 60 * 60_000L -> t + DAY_MS
        else -> 0L
    }

    /**
     * 座位号提取，按「由严到宽」三级兜底：
     *  1. 带车厢：08车12A号 → 08车12A号
     *  2. 卧铺：08车12号下铺 → 08车12号下铺
     *  3. 标签：「座位号：12A」
     *  4. 裸写：12A座 / 12A号 → 12A
     */
    fun extractSeat(text: String): String {
        if (text.isBlank()) return ""

        CAR_SEAT_REGEX.find(text)?.let { m ->
            val car = m.groupValues[1].trim().removePrefix("加").padStart(2, '0')
            val row = m.groupValues[2].trim()
            val letter = m.groupValues[3].uppercase()
            return "${car}车${row}${letter}号"
        }

        BERTH_SEAT_REGEX.find(text)?.let { m ->
            val car = m.groupValues[1].trim().removePrefix("加").padStart(2, '0')
            val row = m.groupValues[2].trim()
            val berth = m.groupValues[3].trim()
            return "${car}车${row}号${berth}"
        }

        // 纯数字座位号（普速硬座，如智行的「16车厢059号」）
        CAR_SEAT_NUM_REGEX.find(text)?.let { m ->
            val car = m.groupValues[1].trim().removePrefix("加").padStart(2, '0')
            val row = m.groupValues[2].trim()
            return "${car}车${row}号"
        }

        SEAT_LABEL_REGEX.find(text)?.let { m ->
            val value = m.groupValues[1].trim()
            CAR_SEAT_REGEX.find(value)?.let { v ->
                val car = v.groupValues[1].trim().removePrefix("加").padStart(2, '0')
                return "${car}车${v.groupValues[2]}${v.groupValues[3].uppercase()}号"
            }
            BARE_SEAT_REGEX.find(value)?.let { v ->
                return "${v.groupValues[1]}${v.groupValues[2].uppercase()}"
            }
            // 「座位：12A」这种没有「座/号」后缀的
            rx("""^([0-9]{1,3})\s*([A-Fa-f])$""").find(value)?.let { v ->
                return "${v.groupValues[1]}${v.groupValues[2].uppercase()}"
            }
            if (value.length in 2..10) return value
        }

        BARE_SEAT_REGEX.find(text)?.let { m ->
            return "${m.groupValues[1]}${m.groupValues[2].uppercase()}"
        }
        return ""
    }
}
