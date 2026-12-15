package com.xiaoyu.trainlive.extra

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.diag.Diag

/**
 * 航旅纵横航班实况（通知 id 3011）。
 *
 * 读航旅纵横（com.umetrip.android.msky.app）的行程/航班动态通知，
 * 正则抠出航班号 / 登机口 / 登机时间 / 值机柜台 / 起飞时间 / 状态，
 * 做成锁屏与胶囊可见的登机卡：机场里不用反复打开 App 确认登机口。
 *
 * 完全依赖航旅纵横的通知文案；改推送或只发营销通知时会退化，需要真机样本再调正则。
 * 只读通知、本机渲染、不上传、不模拟点击。
 */
object FlightManager {
    private const val TAG = "FlightLive"
    const val NOTIFICATION_ID = 3011
    const val PKG = "com.umetrip.android.msky.app"

    private const val ACCENT = 0xFF1F6FEB.toInt()
    private const val ACCENT_NIGHT = 0xFF7FB0FF.toInt()

    // 结束 / 收卡：已到达、取消、行程结束
    private val END = Regex("已到达|已落地|航班到达|已抵达|到达目的地|航班取消|航班已取消|取消航班|已取消|行程结束|行程已完成")
    // 状态关键词（从最需要突出到最普通）
    private val BOARDING = Regex("开始登机|正在登机|登机中|请登机|尽快登机|催促登机|立即登机|最后召集|开始检票|正在检票")
    private val TAKEN_OFF = Regex("已起飞|航班起飞|已经起飞|舱门关闭|已推出")
    private val DELAY = Regex("延误|晚点|推迟|预计晚于|起飞时间变更")
    private val CHECKIN = Regex("值机开放|开放值机|可以值机|开始值机|值机已开放|办理值机|网上值机")
    private val CHANGE = Regex("登机口变更|登机口调整|更改登机口|登机口由.{1,4}变更")

    // 航班号：两位航司代码 + 3~4 位数字（MU5101 / CA1234）；先转大写再匹配
    private val FLIGHT_NO = Regex("(?<![A-Z0-9])([A-Z]{2}\\d{3,4})(?![A-Z0-9])")
    // 登机口：变更后的新登机口优先，其次「登机口 C12 / Gate C12」
    private val GATE_NEW = Regex("(?:变更为|改为|调整至|变更至|改至|更新为)\\s*([A-Za-z]{0,2}\\d{1,3}[A-Za-z]?)(?![0-9:：])")
    private val GATE = Regex(
        "(?:登机口|登机门|Gate)\\s*[:：]?\\s*([A-Za-z]{0,2}\\d{1,3}[A-Za-z]?)(?![0-9:：])",
        RegexOption.IGNORE_CASE,
    )
    // 值机柜台：F01 或 F01-F12
    private val COUNTER = Regex(
        "(?:值机柜台|办理值机|值机岛|柜台)\\s*[:：]?\\s*([A-Za-z0-9]{1,3}(?:\\s*[-~—至]\\s*[A-Za-z0-9]{1,3})?)",
    )
    private val BOARD_TIME = Regex("(?:登机时间|开始登机时间|登机开始)\\s*[:：]?\\s*([01]?\\d|2[0-3])[:：]([0-5]\\d)")
    private val BOARD_TIME2 = Regex("([01]?\\d|2[0-3])[:：]([0-5]\\d)\\s*(?:开始登机|登机)")
    private val DEPART_TIME = Regex("(?:起飞时间|预计起飞时间|计划起飞时间|预计起飞|计划起飞|起飞)\\s*[:：]?\\s*([01]?\\d|2[0-3])[:：]([0-5]\\d)")
    private val DEPART_TIME2 = Regex("([01]?\\d|2[0-3])[:：]([0-5]\\d)\\s*起飞")
    private val DATE = Regex("(\\d{1,2})月(\\d{1,2})日")
    // 航线：上海虹桥 → 北京首都 / 上海虹桥-北京首都 / 从上海虹桥飞往北京首都
    private val ROUTE = Regex(
        "(?:从)?([\\u4e00-\\u9fa5]{2,8})(?:机场)?\\s*(?:→|->|—|－|-|飞往|到)\\s*([\\u4e00-\\u9fa5]{2,8})(?:机场)?",
    )
    private val ROUTE_STOP = listOf("起飞", "登机", "值机", "航班", "延误", "取消", "到达", "预计", "计划", "机场", "时间", "航站楼")

    private val main = Handler(Looper.getMainLooper())
    private var capsule: ExtraLiveCapsule? = null
    private var lastSig = ""
    private var hideTask: Runnable? = null

    fun onNotification(context: Context, sbn: StatusBarNotification) {
        if (!ExtraSwitch.isEnabled(context, ExtraFeature.FLIGHT_LIVE)) return
        if (sbn.packageName != PKG) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val text = FlymeLive.fullText(n)
        if (text.isBlank()) return
        handle(context, text)
    }

    private fun handle(context: Context, text: String) {
        val c = context.applicationContext
        if (END.containsMatchIn(text)) {
            Diag.log("航班", "已到达 / 取消，收卡：${text.take(60)}")
            cancel(c)
            return
        }

        // 过滤营销、优惠券、酒店等无关推送
        val upper = text.uppercase()
        val flightNo = FLIGHT_NO.find(upper)?.groupValues?.get(1).orEmpty()
        val looksFlight = flightNo.isNotBlank() || GATE.containsMatchIn(text) ||
            BOARDING.containsMatchIn(text) || DELAY.containsMatchIn(text) || CHECKIN.containsMatchIn(text)
        if (!looksFlight) return

        val stateLabel = when {
            BOARDING.containsMatchIn(text) -> "登机中"
            TAKEN_OFF.containsMatchIn(text) -> "已起飞"
            DELAY.containsMatchIn(text) -> "延误"
            CHANGE.containsMatchIn(text) -> "登机口变更"
            CHECKIN.containsMatchIn(text) -> "值机开放"
            else -> "计划中"
        }

        val gate = (GATE_NEW.find(text) ?: GATE.find(text))
            ?.groupValues?.get(1)?.uppercase().orEmpty()
        val counter = COUNTER.find(text)?.groupValues?.get(1)
            ?.replace(Regex("\\s+"), "")?.uppercase().orEmpty()
        val board = (BOARD_TIME.find(text) ?: BOARD_TIME2.find(text))?.let {
            "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}"
        }.orEmpty()
        val depart = (DEPART_TIME.find(text) ?: DEPART_TIME2.find(text))?.let {
            "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}"
        }.orEmpty()
        val date = DATE.find(text)?.value.orEmpty()

        val routeMatch = ROUTE.find(text)
        val from = routeMatch?.groupValues?.get(1).orEmpty()
        val to = routeMatch?.groupValues?.get(2).orEmpty()
        val route = if (from.isNotBlank() && to.isNotBlank() &&
            ROUTE_STOP.none { from.contains(it) || to.contains(it) } && from != to
        ) "$from → $to" else ""

        // 签名：状态 + 航班 + 登机口 + 时间；文案没变就不刷
        val sig = "$stateLabel|$flightNo|$gate|$board|$depart|$counter|$route"
        if (sig == lastSig) return
        lastSig = sig

        if (capsule == null) {
            capsule = ExtraLiveCapsule(
                c,
                NOTIFICATION_ID,
                "flight_live_channel",
                "航班实况",
                "航旅纵横航班的登机口、登机时间、值机柜台与延误状态",
                "flight_live_quiet",
                R.drawable.ic_live_flight,
                ACCENT,
            )
        }
        val cap = capsule ?: return

        // 主大字：登机口 > 起飞时间 > 航班号
        val big: String
        val suffix: String
        when {
            gate.isNotBlank() -> { big = gate; suffix = "登机口" }
            depart.isNotBlank() -> { big = depart; suffix = "起飞" }
            flightNo.isNotBlank() -> { big = flightNo; suffix = "航班" }
            else -> { big = stateLabel; suffix = "" }
        }

        // 副行：航班号 + 起飞时间（没有起飞时间就放航线/日期）
        val sub = listOf(
            flightNo.takeIf { it.isNotBlank() },
            when {
                depart.isNotBlank() && big != depart -> "$depart 起飞"
                route.isNotBlank() -> route
                date.isNotBlank() -> date
                else -> null
            },
        ).filterNotNull().joinToString(" · ")

        // 详情行：登机时间与值机柜台拼一行（卡片空间有限，只保留最关键的两项）
        val detail = when {
            board.isNotBlank() && counter.isNotBlank() -> "登机 $board · 值机 $counter"
            board.isNotBlank() -> "登机时间 $board"
            counter.isNotBlank() -> "值机柜台 $counter"
            route.isNotBlank() && sub != route -> "航线 $route"
            date.isNotBlank() && !sub.contains(date) -> "日期 $date"
            else -> ""
        }

        val data = FlightCardData(
            badge = ExtraIcons.renderBoxed(
                c, R.drawable.ic_live_flight, Color.WHITE, ACCENT,
                FlymeLive.dp(c, 14), FlymeLive.dp(c, 4).toFloat(), 0.66f,
            ),
            label = "航旅纵横",
            status = stateLabel,
            big = big,
            suffix = suffix,
            sub = sub,
            detail = detail,
            accentDay = ACCENT,
            accentNight = ACCENT_NIGHT,
            bigTextSizeSp = if (big.length <= 4) 30 else 22,
            mono = gate.isNotBlank() || flightNo == big,
        )

        val launch = c.packageManager.getLaunchIntentForPackage(PKG)
        val click = if (launch != null) {
            PendingIntent.getActivity(
                c, NOTIFICATION_ID, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else null

        val capsuleText = when {
            gate.isNotBlank() -> listOf(flightNo, "登机口$gate").filter { it.isNotBlank() }.joinToString(" · ")
            depart.isNotBlank() -> listOf(flightNo, "$depart 起飞").filter { it.isNotBlank() }.joinToString(" · ")
            flightNo.isNotBlank() -> "$flightNo · $stateLabel"
            else -> "航班 · $stateLabel"
        }
        val smallParts = ArrayList<String>()
        if (flightNo.isNotBlank()) smallParts.add(flightNo)
        smallParts.add(stateLabel)
        if (gate.isNotBlank()) smallParts.add("登机口 $gate")
        val smallText = "航旅纵横 " + smallParts.joinToString(" · ")

        cap.show(
            signature = sig,
            bigLayout = R.layout.live_flight_card,
            title = (if (flightNo.isNotBlank()) "航班 $flightNo " else "航班 ") + stateLabel +
                (if (gate.isNotBlank()) " 登机口 $gate" else ""),
            text = sub.ifBlank { listOf(stateLabel, gate).filter { it.isNotBlank() }.joinToString(" · ") },
            capsuleText = capsuleText,
            capsuleIcon = ExtraIcons.render(c, R.drawable.ic_live_flight, Color.WHITE, FlymeLive.dp(c, 18)),
            smallText = smallText,
            click = click,
            accentColor = ACCENT,
        ) { rv, night -> FlightCard.bind(rv, night, data) }

        // 12 小时兜底收卡，防止漏收到达通知一直挂着
        hideTask?.let { main.removeCallbacks(it) }
        val task = Runnable { cancel(c) }
        hideTask = task
        main.postDelayed(task, 12 * 60 * 60_000L)

        Diag.log("航班", "$stateLabel $flightNo 登机口=$gate 登机=$board 起飞=$depart 柜台=$counter 航线=$route")
        Log.d(TAG, "航班 $stateLabel: ${text.take(100)}")
    }

    fun cancel(c: Context) {
        hideTask?.let { main.removeCallbacks(it) }
        hideTask = null
        capsule?.cancel()
        capsule = null
        lastSig = ""
    }

    fun onSwitchOff(context: Context) = cancel(context.applicationContext)
}
