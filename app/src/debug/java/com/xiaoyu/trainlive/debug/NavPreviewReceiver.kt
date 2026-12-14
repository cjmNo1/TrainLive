package com.xiaoyu.trainlive.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xiaoyu.trainlive.nav.NavGuide
import com.xiaoyu.trainlive.nav.NavLiveCapsule
import com.xiaoyu.trainlive.nav.NavLiveManager

/**
 * 仅 debug：直接喂一份 [NavGuide] 给 [NavLiveCapsule]，用来在真机上验收导航实况 UI。
 * 正常路径是高德 Link SDK → NavLiveManager → NavLiveCapsule，这里跳过 Link，
 * 只验证「卡片长什么样 / 明暗两套颜色 / 各种状态」。
 *
 * 用法：
 *   adb shell am broadcast -a com.xiaoyu.trainlive.DEBUG_NAV -p com.xiaoyu.trainlive --es scenario turn
 * scenario: turn(默认) | left | arrive | stale | fallback | cancel
 */
class NavPreviewReceiver : BroadcastReceiver() {

    companion object {
        private var capsule: NavLiveCapsule? = null
        private var fallbackCapsule: NavLiveCapsule? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        val c = context.applicationContext
        val scenario = intent.getStringExtra("scenario") ?: "turn"
        if (scenario == "cancel") {
            NavLiveManager.stop()
            capsule?.cancel()
            fallbackCapsule?.cancel()
            capsule = null
            fallbackCapsule = null
            return
        }
        val cap = capsule ?: NavLiveCapsule(c).also { capsule = it }
        val now = android.os.SystemClock.elapsedRealtime()
        when (scenario) {
            "left" -> cap.show(
                NavGuide(
                    maneuverId = 2,
                    maneuver = "左转",
                    segmentMeters = 120,
                    remainMeters = 12_400,
                    remainSec = 1_250,
                    curRoad = "人民大道",
                    nextRoad = "长安街",
                    state = 1,
                    at = now,
                ),
                false, "", "",
            )
            "arrive" -> cap.show(
                NavGuide(state = 2, at = now),
                false, "", "",
            )
            "stale" -> cap.show(
                NavGuide(
                    maneuverId = 3,
                    maneuver = "右转",
                    segmentMeters = 300,
                    remainMeters = 5_700,
                    remainSec = 540,
                    curRoad = "中山东路",
                    nextRoad = "建国路",
                    state = 1,
                    at = now - 60_000,
                ),
                true, "", "",
            )
            "fallback" -> {
                fallbackCapsule?.cancel()
                fallbackCapsule = NavLiveCapsule(c, 3992).also {
                    it.show(null, false, "中山东路", "剩余 5.7 公里 · 9 分钟")
                }
            }
            else -> cap.show(
                NavGuide(
                    maneuverId = 3,
                    maneuver = "右转",
                    segmentMeters = 300,
                    remainMeters = 5_700,
                    remainSec = 540,
                    curRoad = "中山东路",
                    nextRoad = "建国路",
                    state = 1,
                    at = now,
                ),
                false, "", "",
            )
        }
    }
}
