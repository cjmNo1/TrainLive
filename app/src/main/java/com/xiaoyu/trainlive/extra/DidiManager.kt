package com.xiaoyu.trainlive.extra

import android.app.Notification
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.diag.Diag

/**
 * 滴滴打车实况（通知 id 3007）。
 *
 * 和高德导航 L1 兜底同一条路线：读滴滴（com.sdu.didi.psnger）的通知文案，
 * 正则抠出接驾态的车牌 / 司机 / 距离 / 到达分钟，做成一张接驾卡。
 * 最大价值：车没到时不用反复切 App 看车牌，锁屏和胶囊直接能看到。
 *
 * 完全依赖滴滴通知文案；滴滴改推送文案或隐藏车牌就会退化，需要真机抓样本再调正则。
 * 这是灰色但低风险的个人自用场景：只读通知、本机渲染、不上传、不模拟点击。
 */
object DidiManager {
    private const val TAG = "DidiLive"
    const val NOTIFICATION_ID = 3007
    const val PKG = "com.sdu.didi.psnger"

    private const val ACCENT = 0xFFFF7A00.toInt()
    private const val ACCENT_NIGHT = 0xFFFFB066.toInt()

    // 接驾 / 行程中 / 结束
    private val PICKUP = Regex("接驾|司机已接驾|司机正在赶来|马上到达|即将到达|已在途中|司机出发")
    private val ONGOING = Regex("行程中|已上车|开始行程|行程开始|正在行程|送驾")
    private val END = Regex("行程结束|已到达目的地|到达终点|订单已完成|行程完成|已下车|感谢乘坐|评价司机|支付成功|待支付")
    // 车牌：[京沪粤苏浙鲁川渝...]·[A-Z0-9] 或 中文+字母数字
    private val PLATE = Regex("[京沪粤苏浙鲁川渝豫冀闽鄂湘皖赣桂琼辽吉黑晋陕甘青宁新蒙贵云藏][A-Z]?[·•]?[A-Z0-9]{5,6}")
    private val DRIVER = Regex("([\\u4e00-\\u9fa5]{1,3})(?:师傅|司机)")
    private val STAR = Regex("([0-9](?:\\.[0-9])?)\\s*(?:分|星|★)")
    private val DIST = Regex("(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val MINUTE = Regex("(\\d{1,3})\\s*(?:分钟|分)(?:钟到达|后到达|到达)?")
    private val ROUTE = Regex("(?:从|上车点[:：]?)\\s*([^,，。!！?？\\s]{2,14})\\s*(?:到|前往|去|→|->)\\s*([^,，。!！?？\\s]{2,14})")
    private val MONEY = Regex("(?:¥|￥)\\s*(\\d+(?:\\.\\d+)?)")

    private val main = Handler(Looper.getMainLooper())
    private var capsule: ExtraLiveCapsule? = null
    private var lastSig = ""
    private var hideTask: Runnable? = null

    /** 通知监听把所有通知送进来，这里只认滴滴且开着开关 */
    fun onNotification(context: Context, sbn: StatusBarNotification) {
        if (!ExtraSwitch.isEnabled(context, ExtraFeature.DIDI)) return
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
            Diag.log("滴滴", "行程结束，收卡：${text.take(60)}")
            cancel(c)
            return
        }
        val pickup = PICKUP.containsMatchIn(text)
        val ongoing = ONGOING.containsMatchIn(text)
        if (!pickup && !ongoing) return // 不是接驾/行程中态，忽略（新订单、优惠券等）

        val plate = PLATE.find(text)?.value?.take(12).orEmpty()
        val driver = DRIVER.find(text)?.groupValues?.get(1).orEmpty()
        val star = STAR.find(text)?.groupValues?.get(1).orEmpty()
        val distRaw = DIST.find(text)
        val dist = distRaw?.let {
            val v = it.groupValues[1].toDoubleOrNull() ?: 0.0
            val u = it.groupValues[2]
            if (u == "米" || u.equals("m", true)) {
                if (v >= 1000) "${"%.1f".format(v / 1000)} 公里" else "${v.toInt()} 米"
            } else "$v 公里"
        }.orEmpty()
        val minute = MINUTE.find(text)?.groupValues?.get(1)
        val route = ROUTE.find(text)
        val from = route?.groupValues?.get(1).orEmpty()
        val to = route?.groupValues?.get(2).orEmpty()
        val money = MONEY.find(text)?.groupValues?.get(1)

        val stateLabel = if (pickup) "司机已接驾" else "行程中"
        // 签名：状态 + 车牌 + 分钟 + 距离，文案没变就不刷
        val sig = "$stateLabel|$plate|$minute|$dist|$money"
        if (sig == lastSig) return
        lastSig = sig

        if (capsule == null) {
            capsule = ExtraLiveCapsule(
                c,
                NOTIFICATION_ID,
                "didi_live_channel",
                "滴滴实况",
                "滴滴接驾 / 行程中的车牌、距离与到达时间",
                "didi_live_quiet",
                R.drawable.ic_live_didi,
                ACCENT,
            )
        }
        val cap = capsule ?: return

        val big = plate.ifBlank { if (pickup) "接驾中" else "行程中" }
        val sub = buildString {
            if (driver.isNotBlank()) append(driver).append("师傅")
            if (star.isNotBlank()) append("　★ ").append(star)
            if (isNotEmpty() && (dist.isNotBlank() || minute != null)) append("　·　")
            if (dist.isNotBlank()) append("距您 ").append(dist)
            if (minute != null) {
                if (dist.isNotBlank()) append(" ")
                append("约 ").append(minute).append(" 分钟")
            }
        }
        val rows = ArrayList<Pair<String, String>>()
        if (from.isNotBlank() || to.isNotBlank()) {
            rows.add("行程" to "$from → $to".trim())
        } else if (dist.isNotBlank()) {
            rows.add("距您" to dist)
        }
        if (minute != null) rows.add("预计到达" to "约 $minute 分钟")
        if (!money.isNullOrBlank()) rows.add("预估车费" to "¥ $money")

        val data = GenericCardData(
            badge = ExtraIcons.renderBoxed(
                c, R.drawable.ic_live_didi, Color.WHITE, ACCENT,
                FlymeLive.dp(c, 14), FlymeLive.dp(c, 4).toFloat(), 0.66f
            ),
            label = "滴滴出行",
            status = stateLabel,
            big = big,
            unit = "",
            suffix = "",
            sub = sub,
            rows = rows,
            hintTap = "点按卡片",
            hint = "打开滴滴查看行程详情",
            accentDay = ACCENT,
            accentNight = ACCENT_NIGHT,
            bigTextSizeSp = if (plate.isNotBlank()) 21 else 24,
            mono = plate.isNotBlank(),
            showSub = sub.isNotBlank(),
        )

        // 点按卡片：打开滴滴 App
        val launch = c.packageManager.getLaunchIntentForPackage(PKG)
        val click = if (launch != null) {
            android.app.PendingIntent.getActivity(
                c, NOTIFICATION_ID, launch,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        } else null

        val capsuleText = if (minute != null) "滴滴 · $minute 分钟到" else "滴滴 · $stateLabel"
        cap.show(
            signature = sig,
            bigLayout = R.layout.live_extra_generic_card,
            title = "滴滴 $stateLabel ${plate}".trim(),
            text = sub.ifBlank { stateLabel },
            capsuleText = capsuleText,
            capsuleIcon = ExtraIcons.render(c, R.drawable.ic_live_didi, Color.WHITE, FlymeLive.dp(c, 18)),
            smallText = "滴滴 $stateLabel${if (minute != null) " · 约 $minute 分钟" else ""}",
            click = click,
            accentColor = ACCENT,
        ) { rv, night -> GenericCard.bind(rv, night, data) }

        // 行程态兜底 4 小时后自动收卡，防止结束后没收到通知而一直挂着
        hideTask?.let { main.removeCallbacks(it) }
        val task = Runnable { cancel(c) }
        hideTask = task
        main.postDelayed(task, 4 * 60 * 60_000L)

        Diag.log("滴滴", "$stateLabel 车牌=$plate 距=$dist 到达=$minute 分 行程=$from→$to 金额=$money")
        Log.d(TAG, "滴滴 $stateLabel: ${text.take(100)}")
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
