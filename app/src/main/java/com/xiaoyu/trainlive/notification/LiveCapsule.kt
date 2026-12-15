package com.xiaoyu.trainlive.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.data.TripKind
import kotlin.math.ceil

/**
 * 行程实况胶囊 —— 核心渲染类。
 *
 * 原理（来自 Flyme 公开能力，PinMe / starSchedule 同款）：
 * 给 Notification 塞一组 notification.live.* 的 Bundle extras，
 * 系统识别为「实况通知」，在锁屏底部、状态栏、息屏显示成胶囊/卡片。
 * 同一个 notificationId 反复 notify 即可刷新内容，cancel 即消失。
 *
 * 降级策略：非 Flyme / 实况关闭 → 普通常驻通知，保证任何机型都能看到提醒。
 */
class LiveCapsule(
    private val context: Context,
    /** 通知 id：所有场景共用同一条实况通知 */
    private val notificationId: Int = NOTIFICATION_ID,
    /** true=这条通知同时顶着前台服务，撤下时退回静音占位；false=撤下时直接 cancel */
    private val foreground: Boolean = true,
) {

    private val nm = context.getSystemService<NotificationManager>()!!
    private val capsuleColor = "#FF6D00" // 默认橙色胶囊
    /** 上次推送的内容签名；内容未变时跳过 notify，实现「只在关键节点弹」 */
    private var lastSignature: String? = null
    /** 上次推送时是不是深色卡片：明暗切换要强制重画（容器颜色由系统给） */
    private var lastNight: Boolean? = null
    /** 上次推送的关键信息签名：只变了剩余时长/进度时走静默刷新 */
    private var lastKeySignature: String? = null

    companion object {
        private const val TAG = "LiveCapsule"

        /** 轨道左右各留多少 dp（实测值，见 [trackWidthPx]） */
        private const val TRACK_SIDE_DP = 48.5f
        private const val CHANNEL_ID = "trip_live_channel"
        /** 非 Flyme 机型的常驻渠道：低优先级，常驻可见但不响不弹 */
        private const val QUIET_CHANNEL_ID = "trip_live_quiet"

        /**
         * 实况通知的 id，**同时也是前台服务的通知 id**。
         *
         * 以前前台服务用自己的 4001、实况用 3001，于是通知栏和锁屏上永远并排
         * 两条：一条实况卡，一条「行程实况运行中」的说明文字。真机上看着就是
         * 同一件事提醒两遍。
         *
         * Android 要求前台服务必须挂一条通知，绕不开；那就让这条通知**就是**
         * 实况本身 —— 服务用本 id 起前台，[show] 用同一个 id 反复 notify 覆盖，
         * 卡片不在时退回 [quiet] 的占位版。
         */
        const val NOTIFICATION_ID = 3001
    }

    init {
        createChannel()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.channel_live_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.channel_live_desc)
                setBypassDnd(true)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)

            // 降级通道：常驻可见，但低优先级（不响铃、不弹横幅、不打扰）
            val quiet = NotificationChannel(
                QUIET_CHANNEL_ID,
                "行程实况（常驻）",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "非 Flyme 机型的常驻行程提醒，随状态实时更新"
                setShowBadge(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(quiet)
        }
    }

    /**
     * 按场景挑图标：火车 / 飞机 / 电影。
     *
     * 双保险：scene 之外再看 isFlight。历史上有卡片只填了 isFlight 没填 scene，
     * 结果航班落地卡顶着一枚火车图标。
     */
    private fun iconRes(card: LiveCard): Int = when {
        card.scene == TripKind.SHOW -> R.drawable.ic_movie_card
        card.isFlight || card.scene == TripKind.FLIGHT -> R.drawable.ic_flight_card
        else -> R.drawable.ic_train_card
    }

    /** 检测 Flyme 实况通知是否可用 */
    fun isFlymeLiveAvailable(): Boolean {
        if (!Build.MANUFACTURER.equals("meizu", ignoreCase = true)) return false
        if (getFlymeVersion() < 11) return false
        if (context.checkSelfPermission("flyme.permission.READ_NOTIFICATION_LIVE_STATE")
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "缺少 flyme.permission.READ_NOTIFICATION_LIVE_STATE")
            return false
        }
        return try {
            val call = context.contentResolver.call(
                "content://com.android.systemui.notification.provider".toUri(),
                "isNotificationLiveEnabled",
                null as String?,
                null as Bundle?,
            )
            call?.getBoolean("result", false) ?: false
        } catch (e: Throwable) {
            Log.w(TAG, "检测 Flyme 实况开关失败: ${e.message}")
            false
        }
    }

    private fun getFlymeVersion(): Int {
        val display = Build.DISPLAY ?: return -1
        return Regex("""Flyme\s*([0-9]+)""").find(display)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: -1
    }

    /**
     * 展示 / 刷新实况卡片。
     *
     * 关键节点驱动：只在 [LiveCard.signature] 变化时 notify。
     * 其中「剩余时长」「轨道进度」这两个字段每隔几分钟就会变 —— 这类更新
     * 走**静默通道**（[Notification.Builder.setSilent]），内容照常刷新，
     * 但不响铃、不震动；只有状态真正推进（候车 → 检票 → 运行 → 到站）才正常提醒。
     *
     * @param arrived 已到达/已取消 → 取消通知
     */
    fun show(card: LiveCard, arrived: Boolean) {
        if (arrived) {
            cancel()
            return
        }
        val signature = card.signature()
        // 卡片文字色是按明暗算好的，但卡片底下那层圆角容器由系统给 ——
        // 只比内容签名就会漏掉「切了深色但内容没变」，于是深色容器里留着
        // 一份浅色渲染的卡片：主标题被系统反相成白色，座位行还是深灰，
        // 看着像半张卡没渲染出来。明暗变了也算一次真变化。
        val night = isNightMode()
        val modeChanged = lastNight != null && lastNight != night
        if (signature == lastSignature && !modeChanged) return
        lastSignature = signature
        lastNight = night

        val keySignature = card.keySignature()
        // 首次出现（lastKeySignature 为空）要正常提醒；之后只有关键信息没变才静默。
        // 单纯换明暗不该响铃。
        val silent = !modeChanged && lastKeySignature != null && keySignature == lastKeySignature
        lastKeySignature = keySignature

        // 通知渲染无论出什么问题都不能把前台服务带崩（服务崩了用户看到的就是闪退）
        try {
            if (isFlymeLiveAvailable()) {
                showFlyme(card, silent)
            } else {
                showFallback(card, silent)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "渲染实况失败: ${e.message}", e)
            runCatching { showFallback(card, silent) }
        }
    }

    /**
     * 卡片主色（智行蓝），与「运行中」状态同色，也是进度条的默认色。
     *
     * v1.12：靛紫 → 智行蓝。紫在浅蓝灰的通知底上偏「潮牌」，和车票这件事
     * 本来没什么关系；智行那颗正蓝更像一张票该有的颜色 —— 冷静、可信、
     * 白字压得住（对比 4.0:1），也不会和橙色的「待发车」抢眼。
     */
    private val ACCENT = Color.parseColor("#FF2E7BF6")

    /**
     * 构造「展开卡片」的 RemoteViews。
     *
     * 单独抽出来是为了让 debug 的离屏渲染能拿到同一份视图 —— 通知面板
     * 与锁屏在真机上截不到（系统画在 SystemUI 的会话里），预览页需要
     * 用同一份代码路径画出卡片，否则截出来的图和线上不是一回事。
     *
     * @param night 深色卡片。默认按系统取，预览时可以直接指定。
     */
    internal fun buildBigViews(card: LiveCard, night: Boolean = isNightMode()): RemoteViews {
        // 航班走「航线时间轴」专属版式（方案 G 版式 + C 家族白底蓝调配色，整卡位图见 FlightBoardCard）；
        // 火车 / 演出仍用下面的 live_card.xml。
        if (card.scene == TripKind.FLIGHT || card.isFlight) {
            return RemoteViews(context.packageName, R.layout.live_flight_board).apply {
                setImageViewBitmap(R.id.flight_board_img, FlightBoardCard.render(context, card, night))
            }
        }
        val rgb = Color.parseColor(card.statusColor)

        // 卡片背景透明，由 Flyme 的圆角容器当底（避免「大圈套小圈」）。
        // 容器明暗跟随系统，因此文字色也要跟着切换，否则深色模式会黑字黑底。
        val cPrimary = if (night) Color.WHITE else Color.parseColor("#FF16181C")
        val cSecondary = if (night) Color.parseColor("#FFB9BEC6") else Color.parseColor("#FF5A6068")
        val cMeta = if (night) Color.parseColor("#FFE8EAED") else Color.parseColor("#FF33363B")

        // A2 的视觉核心：状态由「实心胶囊」这块形状承载。
        // Flyme 渲染展开卡片时会覆盖单个 TextView 的 setTextColor，
        // 唯有色块/色条这类形状不受影响，所以状态色必须画在背景上。
        //
        // 底色两种模式**一样**，不做「深色下提亮」：提亮是把颜色往白里掺，
        // 白字反而更糊 —— 「即将到站」那颗红胶囊就被掺成了浅三文鱼色，
        // 白字压上去只有 3:1，锁屏上看着像没渲染完。深色卡片上原本就够
        // 显眼的红/绿不必提亮，原本偏暗的蓝在深灰底上也还有 3.4:1 的边界。
        val pillColor = rgb
        // 胶囊内文字按底色亮度自动取黑/白，任何状态色都读得清
        val onPill = textOn(pillColor)

        // 卡片自己的配色是**固定的**，不随状态跳。
        //
        // 一张卡可能在锁屏上待几小时，底色跟着状态一路从橙变紫再变绿，看着像
        // 换了个应用；而且每次刷新都要重新认一遍「这张卡是什么色 = 现在什么状态」，
        // 反而增加认知负担。所以卡片统一用品牌蓝，和进度条同色（也就是「在路上」
        // 那一档），只有两处小面积元素承担状态表达：
        //   1. 状态胶囊的底色（下面 pillColor）
        //   2. 胶囊里的文字颜色（textOn 按底色取深/浅）
        // 状态栏实况胶囊同样走状态色，和卡片上这枚胶囊保持一致。
        val tileColor = if (night) ColorUtils.blendARGB(ACCENT, Color.BLACK, 0.20f) else ACCENT

        // 场景图标：火车 / 飞机
        val icon = iconRes(card)

        // 旅途寄语：同一趟车同一阶段固定一句，阶段推进才换，不会逐次亮屏。
        // 必须同时画进卡片（锁屏看的是 RemoteViews）和通知正文（下拉面板 / 标准机型）。
        val blessing = Blessing.of(
            card.progress,
            "${card.trainNo}|${card.statusShort}|${card.progress / 10}",
            card.isFlight,
            scene = card.scene,
        )

        // 展开卡片 = 自定义 RemoteViews，通过 notification.live.capsule.content.remote.view
        // 交给 Flyme 渲染。布局见 live_card.xml。
        //
        // 注意：状态胶囊 / 图标色块 / 行程轨道全部是「预先画好的位图」。
        // 原因是 Flyme 渲染展开卡片时会覆盖对单个 TextView 的 setTextColor，
        // 纯文字状态永远只有一个颜色；而位图是像素，系统改不动。
        val view = RemoteViews(context.packageName, R.layout.live_card).apply {
            setImageViewBitmap(R.id.live_tile, renderTile(icon, tileColor))

            setTextViewText(R.id.live_train, card.trainNo.ifBlank { "行程" })
            setTextColor(R.id.live_train, cPrimary)

            setTextViewText(R.id.live_note, flightFacts(card) ?: blessing)
            setTextColor(R.id.live_note, cSecondary)

            setImageViewBitmap(
                R.id.live_pill,
                renderPill(card.statusShort.ifBlank { card.statusLabel }, pillColor, onPill),
            )

            setTextViewText(R.id.live_seat, card.seat.ifBlank { "座位待确认" })
            setTextColor(R.id.live_seat, cMeta)

            // 座位行右侧：未发车是检票口，上车后换成剩余时间
            setTextViewText(R.id.live_trailing, card.trailing)
            setTextColor(R.id.live_trailing, cMeta)

            setTextViewText(R.id.live_from, card.fromStation.ifBlank { "—" })
            setTextColor(R.id.live_from, cPrimary)

            setTextViewText(R.id.live_depart_time, card.timeText)
            setTextColor(R.id.live_depart_time, cSecondary)

            // 方向提示：两侧站名都是粗体黑字，平铺在一起时第一眼要靠字重去猜方向，
            // 加一个弱化的箭头，视线就能顺着「出发 → 到达」走。
            setTextViewText(R.id.live_arrow, "→")
            setTextColor(R.id.live_arrow, cSecondary)

            setTextViewText(R.id.live_to, card.toStation.ifBlank { "—" })
            setTextColor(R.id.live_to, cPrimary)

            setTextViewText(R.id.live_arrive_time, card.arriveTimeText.ifBlank { "—" })
            setTextColor(R.id.live_arrive_time, cPrimary)

            // 到达时刻的强调交给字重（XML 里 bold），不再随状态改字号。
            // 早先「上车后把到达放大、发车缩小」会让左右两侧变成两种版式，
            // 一眼看过去像没对齐；现在两侧同字号，只有粗细不同。

            // 行程轨道：轨道和圆点分两层。
            // 合成一张位图时，只要 ImageView 的实际尺寸和位图比例不一致，
            // fitXY 就会把圆点拉成椭圆（卡片可用高度比预期矮，纵向被压 30%）。
            // 拆开后轨道随便拉伸，圆点用 centerInside 等比缩放，怎么压都是正圆。
            val dotIcon = if (card.progress >= 100) R.drawable.ic_check_card else icon
            setImageViewBitmap(R.id.live_track, renderRail(tileColor, card.progress, night))
            setImageViewBitmap(R.id.live_dot, renderDot(tileColor, dotIcon))
            setFloat(R.id.live_dot, "setTranslationX", dotOffset(card.progress))
        }
        return view
    }

    private fun showFlyme(card: LiveCard, silent: Boolean) {
        val rgb = Color.parseColor(card.statusColor)
        val night = isNightMode()
        val cPrimary = if (night) Color.WHITE else Color.parseColor("#FF16181C")
        val icon = iconRes(card)

        val big = buildBigViews(card, night)

        // 锁屏正文里也要写一句（下面 bodyText），与卡片里那句保持一致
        val blessing = Blessing.of(
            card.progress,
            "${card.trainNo}|${card.statusShort}|${card.progress / 10}",
            card.isFlight,
            scene = card.scene,
        )

        // 折叠态：单行，同样带场景图标
        val small = RemoteViews(context.packageName, R.layout.live_card_small).apply {
            // 图标画成位图再给，别用 setImageViewResource —— 资源里的
            // fillColor 走 values-night，而本应用资源被钉在浅色，
            // 深色卡片上会留一枚黑图标（见 isNightMode 注释）。
            setImageViewBitmap(R.id.live_small_icon, drawTypeIcon(icon, cPrimary))
            setTextViewText(R.id.live_small_text, card.singleLine().ifBlank { "行程进行中" })
            setTextColor(R.id.live_small_text, cPrimary)
        }

        // 胶囊文字：按阶段挑「此刻唯一有用的那一句」。
        //
        // Flyme 的状态栏胶囊是**定宽**的（魅族 22 / Flyme 12.7 实测 76dp × 22dp，
        // 扣掉左侧图标后只剩约 6 个窄字符的位置），系统不替我们加省略号，
        // 超出的部分直接被右边缘切掉。
        //
        // 所以这里不是「把整张卡塞进去」，而是做取舍：
        //  - 还没上车：车次最有用（此刻要做的就是找车次、找站台）
        //  - 已经上车：车次早背下来了，唯一关心的是几点到 → 换成到达时刻
        //  - 快到了 / 到了：状态本身是信息 → 换成状态词
        // 时刻信息在展开卡片、锁屏正文、负一屏里都有，胶囊只抢最关键的一格。
        val capsuleText = capsuleTextFor(card)

        val capsuleBundle = Bundle().apply {
            putInt("notification.live.capsuleStatus", 1) // 1=进行中, 2=结束
            putInt("notification.live.capsuleType", 1)
            putString("notification.live.capsuleContent", capsuleText)
            putString("notification.live.capsuleTitle", capsuleText)
            // 胶囊底色是大面积纯色，文字/图标的颜色得跟着底色走（同 textOn）
            val onCapsule = textOn(rgb)
            putParcelable(
                "notification.live.capsuleIcon",
                Icon.createWithBitmap(drawTypeIcon(icon, onCapsule)),
            )
            putInt("notification.live.capsuleBgColor", rgb)
            putInt("notification.live.capsuleContentColor", onCapsule)
            // ★ 关键：把自定义 RemoteViews 作为展开卡片交还 Flyme，样式完全由我们掌控
            putParcelable("notification.live.capsule.content.remote.view", big)
        }
        val liveExtras = Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 0) // 0=创建/更新
            putInt("notification.live.type", 10)
            putBundle("notification.live.capsule", capsuleBundle)
        }

        // 锁屏上「标题」这一行写什么，决定用户抬眼看到的第一句话。
        // 之前标题只有车次、正文只有状态，且可见性用系统默认 —— 锁屏开启
        // 「隐藏通知内容」后整块只剩应用名「行程实况 + 已加密」。
        // 现在标题写成「G2483 运行中」，正文写「北京北 → 包头 · 17:03 到达」，
        // 并把可见性显式设为 PUBLIC，锁屏不用解锁也能读到关键信息。
        val headline = buildString {
            append(card.trainNo.ifBlank { "行程" })
            val st = fallbackStatus(card)
            // 状态已包含标题时就不重复拼（如演出标题本身就是状态词）
            if (st.isNotBlank() && !st.contains(card.trainNo)) append(" ").append(st)
        }
        // 锁屏正文：到达/发车时刻 + 一句旅途寄语。
        // 人坐在车上只想知道「几点到」，路线卡片里有，锁屏这一行留给心情。
        val bodyText = buildString {
            // 「—」是「到达时刻未知」的占位，直接拼成「— 到达」读着别扭，
            // 这种情况退回到发车时刻，信息量一样、句子也通顺
            val hasArrival = card.arriveTimeText.isNotBlank() && card.arriveTimeText != "—"
            val clock = when {
                hasArrival -> "${card.arriveTimeText} ${card.arriveVerb}"
                card.timeText.isNotBlank() ->
                    "${card.timeText} ${if (card.isFlight) "起飞" else "发车"}"
                else -> card.route
            }
            if (clock.isNotBlank()) append(clock)
            if (isNotEmpty()) append(" · ")
            append(blessing)
        }

        // 注意：不设置 setOnlyAlertOnce —— Flyme 依靠通知持续处于「活跃提醒」态来识别实况通知，
        // 一旦置位该 flag，系统会不再渲染实况胶囊。减少打扰改由「内容去重 + 静默刷新」实现：
        // 只有剩余时长/进度变化的更新会 setSilent(true)，响铃与震动的通道保留给状态推进。
        // 不调用 setCustomHeadsUpContentView —— 避免每次刷新弹 heads-up 横幅。
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(iconRes(card))
            .setContentTitle(headline)
            .setContentText(bodyText.ifBlank { card.statusLabel })
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .addExtras(liveExtras)
            // 标准通知栏兜底：折叠看 small，展开看 big
            .setCustomContentView(small)
            .setCustomBigContentView(big)
        if (silent) builder.setSilent(true)
        val notification = builder.build()

        try {
            nm.notify(notificationId, notification)
        } catch (e: Throwable) {
            Log.e(TAG, "发送 Flyme 实况失败: ${e.message}")
            showFallback(card, silent)
        }
    }

    /**
     * 非 Flyme 降级：普通常驻通知（任何机型都能看到）。
     *
     * 华为 / 荣耀等机型的「实况窗」属于厂商专有能力（需 HMS 服务端推送），
     * 本地 App 占不到状态栏胶囊位；但把常驻通知做细，下拉面板同样能一眼看到
     * 「G2483 运行中 · 17:03 到达」。Android 12+ 还可用 setShortCriticalText
     * 在状态栏图标旁挂一小段文字，部分 ROM（含鸿蒙）会渲染出来。
     *
     * 用低优先级渠道：常驻可见、不响铃、不弹横幅，避免每次状态变化打扰。
     */
    private fun showFallback(card: LiveCard, silent: Boolean) {
        val status = fallbackStatus(card)
        // 「—」是「到达时刻未知」，别让它拼进「— 到达」
        val arrive = card.arriveTimeText.let { if (it == "—") "" else it }
        val title = if (status.contains(card.trainNo)) status
                    else "${card.trainNo.ifBlank { "行程" }}　$status"

        val detail = buildString {
            if (arrive.isNotBlank()) append("$arrive ${card.arriveVerb}")
            if (card.seat.isNotBlank()) {
                if (isNotEmpty()) append("　·　")
                append(card.seat)
            }
            if (card.gate.isNotBlank()) {
                if (isNotEmpty()) append("　·　")
                append(card.gateLabel).append(card.gate)
            }
            if (card.isFlight && card.boardingTime.isNotBlank()) {
                if (isNotEmpty()) append("　·　")
                append("登机 ").append(card.boardingTime)
            }
            if (card.isFlight && card.counter.isNotBlank()) {
                if (isNotEmpty()) append("　·　")
                append("值机 ").append(card.counter)
            }
            // 展开后的长文本有空间，寄语放最后不抢信息位
            val blessing = Blessing.of(
                card.progress,
                "${card.trainNo}|${card.statusShort}|${card.progress / 10}",
                card.isFlight,
                scene = card.scene,
            )
            if (isNotEmpty()) append("　·　")
            append(blessing)
        }

        val short = when {
            // 手机端（非 Flyme）没有胶囊，状态栏图标旁那一小段能多放两个字，
            // 所以这里给完整的「到达 / 落地」，不像胶囊那样只留一个「到」
            arrive.isNotBlank() && (status == "运行中" || status == "飞行中") ->
                "$arrive ${card.arriveVerb}"
            arrive.isNotBlank() -> "$status · $arrive"
            else -> status
        }

        val builder = NotificationCompat.Builder(context, QUIET_CHANNEL_ID)
            .setSmallIcon(iconRes(card))
            .setContentTitle(title)
            .setContentText(detail.ifBlank { card.route })
            .setSubText(card.route.ifBlank { null })
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail.ifBlank { card.route }))
            .setOngoing(true)
            .setAutoCancel(false)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        // Android 12+：状态栏图标旁的小字，华为/鸿蒙部分版本会显示。
        // 用反射调用：该方法在部分 SDK stub 里没有暴露，直接引用编译不过。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                Notification.Builder::class.java
                    .getMethod("setShortCriticalText", CharSequence::class.java)
                    .invoke(builder, short)
            }
        }
        if (silent) builder.setSilent(true)
        runCatching { nm.notify(notificationId, builder.build()) }
            .onFailure { Log.e(TAG, "降级通知发送失败: ${it.message}") }
    }

    /** 航班专属副信息：登机 07:50 · 值机 F01；没有时返回 null，沿用旅途寄语 */
    private fun flightFacts(card: LiveCard): String? {
        if (!card.isFlight) return null
        val parts = ArrayList<String>(2)
        if (card.boardingTime.isNotBlank()) parts.add("登机 ${card.boardingTime}")
        if (card.counter.isNotBlank()) parts.add("值机 ${card.counter}")
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** 降级通知里的动作词：比卡片更口语一些 */
    private fun fallbackStatus(card: LiveCard): String = when (card.scene) {
        // 演出没有「发车/到站」这套动作，状态短标签本身就是人话
        TripKind.SHOW -> card.statusShort.ifBlank { card.statusLabel }
        else -> when (card.statusShort) {
            // 火车说「已发车」、飞机说「已起飞」，在通知标题里统一成一个动作词；
            // 航班保留「飞行中」，比「运行中」更贴场景，也和胶囊一致
            "已发车" -> "运行中"
            "已起飞" -> "飞行中"
            "即将到站" -> "即将到达"
            // 「即将降落」原样保留：航班上没有「到站」这回事
            "" -> card.statusLabel
            else -> card.statusShort
        }
    }

    /**
     * 状态栏胶囊文案：一格里只说一句最有用的话。
     *
     * 上车之后车次已经不重要了——票在手里、车就在脚下，人真正想知道的是
     * 「还有多久到」。所以位置让给到达时刻；快到站时状态词比时刻更值钱
     * （「19:38」看不出还差几分钟，「即将到站」一眼就懂）。
     *
     * 动词按场景分开：火车「到」，航班「落地」。航班上没有「到站」这个动作，
     * 落地才是那一刻；而且胶囊左侧本来就是飞机图标，配「落地」不用多解释。
     *
     * 长度都控制在胶囊能完整显示的范围内，宁可少说，也不给半截数字。
     * 航班那两个字正好卡在临界点上，所以时间与动词之间**不留空格**
     * （真机逐帧对比：「21:34 落地」最后一个「地」的竖弯钩会被圆角切掉，
     * 去掉空格后留出了约 3dp 的余量，字形完整）。
     */
    private fun capsuleTextFor(card: LiveCard): String {
        val flight = card.isFlight
        val hasArrival = card.arriveTimeText.isNotBlank() && card.arriveTimeText != "—"
        // 火车的「到」只有一个字，留空格读着松快；航班两个字的，空格必须省
        val arriveWord = if (flight) "落地" else "到"
        val gap = if (flight) "" else " "
        // 演出：胶囊只放得下四五个字，状态词比时刻更有用
        if (card.scene == TripKind.SHOW) {
            return when (card.statusShort) {
                "即将散场" -> "快散场"
                "已散场" -> "已散场"
                "" -> card.trainNo.take(5).ifBlank { "演出" }
                else -> card.statusShort
            }
        }
        return when (card.statusShort) {
            "已到站" -> "已到站"
            "已到达", "已落地" -> "已落地"
            "即将到站" -> "快到站"
            "即将降落" -> "快落地"
            "已取消" -> "已取消"
            else -> if (card.progress > 0 && hasArrival) {
                // 已上车 / 已起飞：车次换到达时刻，这是这一刻唯一的信息缺口
                "${card.arriveTimeText}$gap$arriveWord"
            } else if (card.progress > 0) {
                if (flight) "飞行中" else "运行中"
            } else {
                card.trainNo.ifBlank { "行程" }
            }
        }
    }

    /**
     * 实心色块上的文字/图标颜色：浅底配深墨，深底配白。
     *
     * 0.36 是逐色算出来的阈值：橙 #FF8A3D 亮度 0.397，用 0.40 会把「待发车」
     * 判成白字（2.3:1）；压到 0.36 后橙/绿/绿松石走深墨（≈7:1），蓝/紫/红走白字。
     */
    private fun textOn(bg: Int): Int =
        if (ColorUtils.calculateLuminance(bg) > 0.36) {
            Color.parseColor("#FF16181C")
        } else {
            Color.WHITE
        }

    /** 供 debug 预览取当前明暗（与线上同一套判定） */
    internal fun nightCard(): Boolean = isNightMode()

    /**
     * 系统是否深色模式（决定卡片文字用深色还是浅色）
     *
     * 不能只看 `resources.configuration.uiMode`。本应用是**固定浅色**主题
     * （Theme.MaterialComponents.Light，首页设计的就是浅色纸面），AppCompat
     * 会把自身资源的 uiMode 钉在 NO —— 哪怕系统已经切成深色。而通知卡片
     * 的底色是 Flyme 给的圆角容器，它**跟着系统走**，于是出现
     * 「深色容器 + 按浅色选的深墨文字」：整张卡在锁屏上几乎看不见。
     *
     * 所以先看资源（支持随系统变色时最准），资源说浅色再向系统核实一遍。
     * Flyme 把开关记在 Settings.Secure 的 ui_night_mode（2=深色），
     * 兜底再用 UiModeManager 问一次。
     */
    private fun isNightMode(): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (mode == Configuration.UI_MODE_NIGHT_YES) return true
        // UiModeManager 是开关的直接反映，切换后立刻变；Settings.Secure
        // 里那份值偶尔要等系统写盘，先问 UiModeManager。
        val byManager = runCatching {
            val um = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
            um.nightMode == UiModeManager.MODE_NIGHT_YES
        }.getOrDefault(false)
        if (byManager) return true
        return runCatching {
            Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1) == 2
        }.getOrDefault(false)
    }

    /** 把场景图标（火车/飞机）绘制成纯色 Bitmap，供胶囊小图标使用 */
    private fun drawTypeIcon(resId: Int, color: Int): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val drawable = ContextCompat.getDrawable(context, resId) ?: return bmp
        drawable.setTint(color)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bmp
    }

    /**
     * 状态胶囊：圆角实心底 + 文字，整块画成一张位图。
     *
     * 为什么不直接用 TextView + 背景色：Flyme 渲染展开卡片时会重设
     * 单个 TextView 的颜色，只有「像素」不受它控制，所以字和底一起画。
     *
     * v1.11.0：底色改成竖向渐变（上亮下暗 12%），顶部再压一条 1px 高光。
     * 纯平色块在深色卡上像一块塑料贴纸；一点点渐变就能让它看起来是
     * 「一片有厚度的玻璃」，成本几乎为零。
     */
    private fun renderPill(text: String, bg: Int, fg: Int): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * dm.scaledDensity
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val padH = 9f * d
        val padV = 3.4f * d
        val fm = paint.fontMetrics
        val textW = paint.measureText(text)
        val textH = fm.descent - fm.ascent
        val w = ceil(textW + padH * 2).toInt().coerceAtLeast((26 * d).toInt())
        val h = ceil(textH + padV * 2).toInt()

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)

        // 胶囊形裁剪，渐变才不会溢出圆角
        val r = h / 2f
        val body = Path().apply { addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, Path.Direction.CW) }
        c.save()
        c.clipPath(body)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                ColorUtils.blendARGB(bg, Color.WHITE, 0.16f),
                bg,
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)
        // 顶部高光：一条 1px 的白色亮线，玻璃边缘的那点反光
        c.drawRect(
            0f, 0f, w.toFloat(), d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorUtils.setAlphaComponent(Color.WHITE, 90) },
        )
        c.restore()

        paint.color = fg
        c.drawText(text, padH, padV - fm.ascent, paint)
        return bmp
    }

    /** 标题行场景图标块：状态色渐变圆角方块 + 白色火车/飞机 */
    private fun renderTile(iconRes: Int, bg: Int): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val size = (24 * d).toInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)

        val body = Path().apply {
            addRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 8 * d, 8 * d, Path.Direction.CW)
        }
        c.save()
        c.clipPath(body)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                ColorUtils.blendARGB(bg, Color.WHITE, 0.18f),
                ColorUtils.blendARGB(bg, Color.BLACK, 0.10f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)
        c.restore()

        val drawable = ContextCompat.getDrawable(context, iconRes) ?: return bmp
        val inner = (14 * d).toInt()
        val off = (size - inner) / 2
        drawable.setTint(Color.WHITE)
        drawable.setBounds(off, off, off + inner, off + inner)
        drawable.draw(c)
        return bmp
    }

    /**
     * 行程轨道：整宽 8dp 圆角轨 + 状态色渐变进度。
     *
     * 只画轨道，不画圆点 —— 圆点在另一层（见 [renderDot]）。这条位图会被
     * fitXY 横向拉伸，所以宽度取值不用太精确，像素级误差看不出。
     */
    private fun renderRail(accent: Int, progress: Int, night: Boolean): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val w = trackWidthPx()
        val barH = (8 * d).toInt().coerceAtLeast(10)
        val bmp = Bitmap.createBitmap(w, barH, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)
        val r = barH / 2f

        c.drawRoundRect(
            RectF(0f, 0f, w.toFloat(), barH.toFloat()), r, r,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                // 直接给出两档颜色，不再读 R.color.track_bg：那是 values-night
                // 限定符，而本应用资源被钉在浅色（见 isNightMode 注释），
                // 深色卡片上会留一条浅灰轨道。
                color = if (night) {
                    Color.parseColor("#FF3A3F47")
                } else {
                    Color.parseColor("#FFE2E5EA")
                }
            },
        )

        val p = progress.coerceIn(0, 100) / 100f
        if (p > 0f) {
            val fw = (w * p).coerceAtLeast(barH.toFloat())
            c.drawRoundRect(
                RectF(0f, 0f, fw, barH.toFloat()), r, r,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, 0f, fw, 0f,
                        accent,
                        ColorUtils.blendARGB(accent, Color.WHITE, 0.38f),
                        Shader.TileMode.CLAMP,
                    )
                },
            )
        }
        return bmp
    }

    /**
     * 进度上的圆点：白底圆盘 + 状态色图标，到站换成对勾。
     *
     * 位图是正方形、四周留 1dp 透明，ImageView 用 centerInside 缩放，
     * 因此无论容器怎么压，它都是一个正圆而不是椭圆。
     */
    private fun renderDot(accent: Int, iconRes: Int): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val size = (18 * d).toInt().coerceAtLeast(36)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)
        val cx = size / 2f
        val radius = (16 * d) / 2f

        // 落地阴影：给圆盘一点厚度，不然贴在轨道上像贴纸
        c.drawCircle(
            cx, cx, radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ColorUtils.setAlphaComponent(Color.BLACK, 46)
                setShadowLayer(3 * d, 0f, 1.2f * d, ColorUtils.setAlphaComponent(Color.BLACK, 55))
            },
        )
        c.drawCircle(
            cx, cx, radius - 1 * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE },
        )

        val inner = radius * 2 * 0.62f
        ContextCompat.getDrawable(context, iconRes)?.let { icon ->
            icon.setTint(accent)
            icon.setBounds(0, 0, inner.toInt(), inner.toInt())
            c.save()
            c.translate(cx - inner / 2f, cx - inner / 2f)
            icon.draw(c)
            c.restore()
        }
        return bmp
    }

    /**
     * 圆点要往右平移多少像素。
     *
     * 圆点单独成层后，位置得自己算：轨道可用宽减去圆点直径，再乘进度。
     * 这里用屏幕宽减左右内缩估轨道宽度，误差只影响圆点停在哪儿，不影响形状 ——
     * 位置差几 dp 人眼看不出来，形状被压扁才会被一眼发现。
     */
    private fun dotOffset(progress: Int): Float {
        val dotW = (18 * context.resources.displayMetrics.density).toInt()
        val trackW = trackWidthPx()
        // 圆心对准填充末端：按「左边缘 = 宽度 × 进度」算，进度不是一半时
        // 圆心会偏出 (0.5 - p) × 圆点直径 —— p=30% 时偏右 11px，看着像没对齐。
        val center = trackW * (progress.coerceIn(0, 100) / 100f)
        return (center - dotW / 2f).coerceIn(0f, (trackW - dotW).toFloat())
    }

    /**
     * 卡片里那条轨道实际有多宽（px）。
     *
     * RemoteViews 拿不到布局后的视图宽度，只能按屏幕宽减去两侧留白估。
     * 留白是**实测**的：魅族 22 / Flyme 12.7（1200×2670、520dpi）上量到
     * 轨道宽 884px，两侧各 158px ≈ 48.5dp（卡片自己 14dp 内边距 + 容器留白）。
     *
     * 早先写的是 66dp，比真实值多了 33dp：轨道位图被 fitXY 拉伸到真实宽度，
     * 填充比例照样对；但圆点是按这个偏小的宽度算 x 的，于是**进度条已经跑
     * 到 51% 时圆点还停在 45%** —— 看着就是「圆点没跟上进度」。
     */
    private fun trackWidthPx(): Int {
        val dm = context.resources.displayMetrics
        val side = (TRACK_SIDE_DP * dm.density).toInt()
        return (dm.widthPixels - side * 2).coerceAtLeast(480)
    }

    /**
     * 前台服务的占位通知：服务活着但没有卡片可显示时用这条顶着。
     *
     * 走静音渠道，不响不弹，文案只说「已开启」，不要写成又一条提醒。
     */
    fun quiet(): Notification =
        NotificationCompat.Builder(context, QUIET_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_train)
            .setContentTitle("行程提醒已开启")
            .setContentText("进入行程窗口后自动显示实况")
            .setShowWhen(false)
            .setOngoing(true)
            .setSilent(true)
            .build()

    fun cancel() {
        // 前台服务那条不能 nm.cancel：id 同时顶着服务通知，撤掉后系统会补一条
        // 「应用正在运行」的兜底通知，反而更吵。退回静音占位；真正的移除交给
        // 服务销毁时的 [remove]。
        if (foreground) nm.notify(notificationId, quiet())
        else runCatching { nm.cancel(notificationId) }
        lastSignature = null
        lastKeySignature = null
    }

    /** 服务真正销毁时调用：彻底移除通知 */
    fun remove() {
        runCatching { nm.cancel(notificationId) }
        lastSignature = null
        lastKeySignature = null
    }
}
