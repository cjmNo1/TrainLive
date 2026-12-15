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
 * 外卖配送实况（通知 id 3008 / 3009）。
 *
 * 参考 Flyme 自带外卖实况的视觉：品牌色 + 预计送达大字 + 4 节点配送进度时间轴。
 * 数据源与滴滴同路线——读外卖 App 的通知文案，正则抠出配送阶段 / 预计送达 / 骑手 / 距离 / 商家。
 *
 * 两个平台共用本类，只靠 [DeliveryConfig] 区分包名、名称、品牌色与通知 id：
 *   淘宝闪购 = me.ele（饿了么升级），蓝色；京东外卖 = com.jd.waimai，红色。
 * 完全依赖通知文案，平台改推送就会退化，需要真机抓样本再调正则；只读通知、本机渲染、不上传。
 */
open class DeliveryManager(private val cfg: DeliveryConfig) {

    data class DeliveryConfig(
        val pkg: String,
        val feature: ExtraFeature,
        val notifId: Int,
        val channelId: String,
        val channelName: String,
        val channelDesc: String,
        val quietChannelId: String,
        val smallIcon: Int,
        /** 展开卡顶栏来源名 */
        val label: String,
        /** 胶囊前缀，如「闪购」「京东」 */
        val capsulePrefix: String,
        val accentDay: Int,
        val accentNight: Int,
        val logTag: String,
    )

    // 配送阶段（从早到晚）
    private val ACCEPT = Regex("商家已接单|已接单|商家接单|订单已确认|备餐中|制作中|商家正在")
    private val PICKED = Regex("骑手已取餐|已取餐|取餐中|骑手取餐|餐品已取|已拿到餐")
    private val DELIVER = Regex("配送中|正在配送|骑手已出发|骑手正在|已出发|距您|距离您|还有.{0,4}送达")
    private val NEAR = Regex("即将送达|马上送达|即将到达|马上到|快到了|请准备取餐|马上就到|距您.{0,6}(米|m)")
    private val END = Regex("已送达|订单已完成|配送完成|已收货|已送到|感谢惠顾|请查收|订单已结束")

    // 预计送达：具体时刻优先，其次「N 分钟后」
    private val ETA_CLOCK = Regex("(?:预计|预计送达|送达时间|预计到达)[^0-9]{0,6}([01]?[0-9]|2[0-3])[:：]([0-5][0-9])")
    private val ETA_MIN = Regex("(?:预计|约|大约)?\\s*([0-9]{1,3})\\s*(?:分钟|分)(?:钟后|后)?(?:送达|到达|到)?")
    // 骑手名兼容两种写法：「骑手张三」「张三骑手」；并滤掉「骑手正在…」这类非人名
    private val RIDER_AFTER = Regex("(?:骑手|小哥|师傅|配送员)\\s*([\\u4e00-\\u9fa5]{2,4})")
    private val RIDER_BEFORE = Regex("([\\u4e00-\\u9fa5]{2,4})(?:骑手|小哥|师傅|配送员)")
    private val RIDER_STOP = setOf("正在", "已经", "配送", "已出", "即将", "马上", "师傅", "小哥")
    private val DIST = Regex("(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)(?![A-Za-z])", RegexOption.IGNORE_CASE)
    // 商家名要求「来自XX」或「商家:XX」（带冒号），避免把「商家备餐中」的状态误当成店名
    private val SHOP = Regex("(?:来自\\s*|(?:商家|店铺)[:：]\\s*)([^,，。!！?？\\s]{2,18})")

    private val main = Handler(Looper.getMainLooper())
    private var capsule: ExtraLiveCapsule? = null
    private var lastSig = ""
    private var hideTask: Runnable? = null

    fun onNotification(context: Context, sbn: StatusBarNotification) {
        if (!ExtraSwitch.isEnabled(context, cfg.feature)) return
        if (sbn.packageName != cfg.pkg) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val text = FlymeLive.fullText(n)
        if (text.isBlank()) return
        handle(context, text)
    }

    private fun handle(context: Context, text: String) {
        val c = context.applicationContext
        if (END.containsMatchIn(text)) {
            Diag.log(cfg.logTag, "送达，收卡：${text.take(60)}")
            cancel(c)
            return
        }

        // 阶段：3 即将送达 > 2 配送中 > 1 已取餐 > 0 已接单；都不认则忽略（优惠券/营销等）
        val stage: Int
        val stateLabel: String
        when {
            NEAR.containsMatchIn(text) -> { stage = 3; stateLabel = "即将送达" }
            DELIVER.containsMatchIn(text) -> { stage = 2; stateLabel = "配送中" }
            PICKED.containsMatchIn(text) -> { stage = 1; stateLabel = "骑手已取餐" }
            ACCEPT.containsMatchIn(text) -> { stage = 0; stateLabel = "商家已接单" }
            else -> return
        }

        val etaClock = ETA_CLOCK.find(text)?.let { "${it.groupValues[1]}:${it.groupValues[2]}" }
        val etaMin = ETA_MIN.find(text)?.groupValues?.get(1)
        val rider = listOfNotNull(
            RIDER_AFTER.find(text)?.groupValues?.get(1),
            RIDER_BEFORE.find(text)?.groupValues?.get(1),
        ).firstOrNull { it !in RIDER_STOP }.orEmpty()
        val distRaw = DIST.find(text)
        val dist = distRaw?.let {
            val v = it.groupValues[1].toDoubleOrNull() ?: 0.0
            val u = it.groupValues[2]
            if (u == "米" || u.equals("m", true)) {
                if (v >= 1000) "${"%.1f".format(v / 1000)}公里" else "${v.toInt()}米"
            } else "${trimNum(v)}公里"
        }.orEmpty()
        val shop = SHOP.find(text)?.groupValues?.get(1).orEmpty()

        // 主文案：具体时刻 > N 分钟 > 阶段名
        val big: String
        val unit: String
        val suffix: String
        val bigSize: Int
        when {
            etaClock != null -> { big = etaClock; unit = ""; suffix = "预计送达"; bigSize = 30 }
            etaMin != null -> { big = etaMin; unit = "分钟"; suffix = "后送达"; bigSize = 32 }
            else -> { big = stateLabel; unit = ""; suffix = ""; bigSize = 21 }
        }

        val sub = buildString {
            if (rider.isNotBlank()) append(rider).append("骑手")
            if (dist.isNotBlank()) {
                if (isNotEmpty()) append("　·　")
                append("距您 ").append(dist)
            }
            if (shop.isNotBlank()) {
                if (isNotEmpty()) append("　·　")
                append(shop)
            }
        }

        // 签名：阶段 + 送达时间 + 距离 + 骑手，文案没变就不刷
        val sig = "$stage|$etaClock|$etaMin|$dist|$rider|$shop"
        if (sig == lastSig) return
        lastSig = sig

        if (capsule == null) {
            capsule = ExtraLiveCapsule(
                c, cfg.notifId, cfg.channelId, cfg.channelName, cfg.channelDesc,
                cfg.quietChannelId, cfg.smallIcon, cfg.accentDay,
            )
        }
        val cap = capsule ?: return

        val data = DeliveryCardData(
            badge = ExtraIcons.renderBoxed(
                c, cfg.smallIcon, Color.WHITE, cfg.accentDay,
                FlymeLive.dp(c, 16), FlymeLive.dp(c, 4).toFloat(), 0.66f,
            ),
            label = cfg.label,
            status = stateLabel,
            big = big,
            unit = unit,
            suffix = suffix,
            sub = sub,
            stage = stage,
            hintTap = "点按卡片",
            hint = "打开${cfg.label}查看配送详情",
            accentDay = cfg.accentDay,
            accentNight = cfg.accentNight,
            bigTextSizeSp = bigSize,
        )

        val launch = c.packageManager.getLaunchIntentForPackage(cfg.pkg)
        val click = if (launch != null) {
            android.app.PendingIntent.getActivity(
                c, cfg.notifId, launch,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        } else null

        val capsuleText = when {
            etaClock != null -> "${cfg.capsulePrefix} · $etaClock 送达"
            etaMin != null -> "${cfg.capsulePrefix} · $etaMin 分钟"
            else -> "${cfg.capsulePrefix} · $stateLabel"
        }
        cap.show(
            signature = sig,
            bigLayout = R.layout.live_delivery_card,
            title = "${cfg.label} $stateLabel $big $unit".trim(),
            text = sub.ifBlank { "$stateLabel $suffix".trim() },
            capsuleText = capsuleText,
            capsuleIcon = ExtraIcons.render(c, cfg.smallIcon, Color.WHITE, FlymeLive.dp(c, 18)),
            smallText = "${cfg.label} $stateLabel${if (etaMin != null) " · 约 $etaMin 分钟" else ""}",
            click = click,
            accentColor = cfg.accentDay,
            nightCapsuleBg = cfg.accentNight,
        ) { rv, night -> DeliveryCard.bind(rv, night, data) }

        // 配送态兜底 3 小时后自动收卡
        hideTask?.let { main.removeCallbacks(it) }
        val task = Runnable { cancel(c) }
        hideTask = task
        main.postDelayed(task, 3 * 60 * 60_000L)

        Diag.log(cfg.logTag, "$stateLabel 送达=$big$unit 骑手=$rider 距=$dist 商家=$shop")
        Log.d(cfg.logTag, "${cfg.label} $stateLabel: ${text.take(100)}")
    }

    fun cancel(c: Context) {
        hideTask?.let { main.removeCallbacks(it) }
        hideTask = null
        capsule?.cancel()
        capsule = null
        lastSig = ""
    }

    fun onSwitchOff(context: Context) = cancel(context.applicationContext)

    private fun trimNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(java.util.Locale.US, "%.1f", v)
}

/** 淘宝闪购（me.ele，饿了么升级）：品牌蓝 */
object TaobaoFlashManager : DeliveryManager(
    DeliveryConfig(
        pkg = "me.ele",
        feature = ExtraFeature.FLASH,
        notifId = 3008,
        channelId = "flash_live_channel",
        channelName = "淘宝闪购实况",
        channelDesc = "淘宝闪购配送进度：预计送达与骑手距离",
        quietChannelId = "flash_live_quiet",
        smallIcon = R.drawable.ic_live_flash,
        label = "淘宝闪购",
        capsulePrefix = "闪购",
        accentDay = 0xFF1677FF.toInt(),
        accentNight = 0xFF69B1FF.toInt(),
        logTag = "闪购Live",
    )
)

/** 京东外卖（com.jd.waimai）：京东红 */
object JDWaimaiManager : DeliveryManager(
    DeliveryConfig(
        pkg = "com.jd.waimai",
        feature = ExtraFeature.JD,
        notifId = 3009,
        channelId = "jdwm_live_channel",
        channelName = "京东外卖实况",
        channelDesc = "京东外卖配送进度：预计送达与骑手距离",
        quietChannelId = "jdwm_live_quiet",
        smallIcon = R.drawable.ic_live_jd,
        label = "京东外卖",
        capsulePrefix = "京东",
        accentDay = 0xFFE1251B.toInt(),
        accentNight = 0xFFFF6B6B.toInt(),
        logTag = "京东Live",
    )
)
