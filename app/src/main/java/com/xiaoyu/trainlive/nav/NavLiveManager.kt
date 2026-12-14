package com.xiaoyu.trainlive.nav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.xiaoyu.trainlive.diag.Diag

/**
 * 导航实况的进程内控制器。
 *
 * 为什么不另起一个前台服务：
 *  - 触发点就在通知监听服务（用户已授「通知使用权」，系统会一直绑着它），
 *    高德导航通知一秒一更新，天然会把链路重新唤醒；
 *  - Android 12+ 对后台启动前台服务限制很严，从通知监听回调里拉 FGS
 *    有可能被系统直接拒掉（ForegroundServiceStartNotAllowedException），
 *    反而让整套功能时灵时不灵；
 *  - 不占 FGS，也就不会多一条「应用正在运行」的常驻通知，只留实况本身。
 *
 * 数据源优先级：高德 Link SDK 结构化数据 > 高德导航通知文案兜底。
 * 注意：Link SDK（车机/眼镜那套）只在驾车类模式（驾车/摩托）下发转向引导，
 * 步行/骑行导航拿不到 type4，会一直走通知文案兜底（NavNotify 已按模式/距离/时长解析）。
 */
object NavLiveManager {

    private const val TAG = "NavLive"
    /** 超过 45 秒没有新数据：卡片保留，文案加「信号弱」（隧道/地库很常见） */
    private const val STALE_MS = 45_000L
    /** 收到结束事件后，让「已到达目的地」停留多久再撤卡 */
    private const val END_HOLD_MS = 3_000L
    /** 彻底没动静的僵尸兜底：半小时没任何更新就收掉 */
    private const val ZOMBIE_MS = 30 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var capsule: NavLiveCapsule? = null
    private var fbMain = ""
    private var fbSub = ""
    private var fbAt = 0L
    private var lastGuideAt = 0L
    private var started = false
    private var endAt = 0L
    /** Link 报「已到达/已停止」收卡后的抑制窗口：高德通知若还没撤，别立刻又把它拉起来 */
    private var suppressUntil = 0L

    private val watchdog = object : Runnable {
        override fun run() {
            if (!started) return
            val ctx = app ?: return
            if (!NavSwitch.isEnabled(ctx)) {
                stop()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (endAt > 0 && now - endAt > END_HOLD_MS) {
                // 给 30 秒冷却：高德那条通知可能还没撤，下一秒又开始推，
                // 不冷却的话会「收卡 → 重建 → 收卡」来回闪
                suppressUntil = now + 30_000L
                stop()
                return
            }
            val g = AmapLink.current(now)
            when {
                g == null -> {
                    // Link 没数据（地铁/公交、绑定失败）：靠通知文案兜底；
                    // 30 分钟没有任何更新，按僵尸卡收掉
                    if (now - maxOf(fbAt, lastGuideAt) > ZOMBIE_MS) {
                        stop()
                        return
                    }
                    capsule?.show(null, false, fbMain, fbSub)
                }
                g.state != 1 -> {
                    capsule?.show(g, false, fbMain, fbSub)
                    if (endAt == 0L) endAt = now
                }
                else -> {
                    val stale = now - g.at > STALE_MS
                    capsule?.show(g, stale, fbMain, fbSub)
                }
            }
            main.postDelayed(this, 5_000L)
        }
    }

    /** 通知监听里看到高德导航通知时调用；主/副文案是通知兜底值 */
    fun start(context: Context, mainText: String, subText: String) {
        val c = context.applicationContext
        if (!NavSwitch.isEnabled(c)) return
        if (SystemClock.elapsedRealtime() < suppressUntil) return
        app = c
        if (mainText.isNotBlank()) fbMain = mainText
        if (subText.isNotBlank()) fbSub = subText
        fbAt = SystemClock.elapsedRealtime()

        if (!started) {
            started = true
            endAt = 0L
            lastGuideAt = 0L
            Diag.log("导航", "识别到高德导航通知，启动导航实况；兜底文案=「$mainText / $subText」")
            capsule = NavLiveCapsule(c)
            AmapLink.onUpdate = { g ->
                main.post {
                    if (!started) return@post
                    lastGuideAt = SystemClock.elapsedRealtime()
                    if (g.state == 1) {
                        endAt = 0L
                    } else if (endAt == 0L) {
                        endAt = lastGuideAt
                    }
                    val stale = g.state == 1 && AmapLink.isStale(g)
                    capsule?.show(g, stale, fbMain, fbSub)
                }
            }
            AmapLink.ensureStarted(c)
            main.removeCallbacks(watchdog)
            main.postDelayed(watchdog, 2_000L)
            Log.d(TAG, "导航实况启动")
        }
        // 立刻先出一版兜底卡：高德导航一出现就有东西看，不用等 Link 认证
        val g = AmapLink.current()
        if (g == null) capsule?.show(null, false, fbMain, fbSub)
    }

    fun stop() {
        if (!started) return
        Diag.log("导航", "导航实况停止")
        started = false
        endAt = 0L
        main.removeCallbacks(watchdog)
        AmapLink.onUpdate = null
        AmapLink.stop()
        capsule?.cancel()
        capsule = null
        fbMain = ""
        fbSub = ""
        Log.d(TAG, "导航实况停止")
    }

    fun isRunning(): Boolean = started
}
