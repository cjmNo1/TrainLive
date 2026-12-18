package com.xiaoyu.trainlive.widget

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.xiaoyu.trainlive.MainActivity

/**
 * 桌面插件点击中转页（全透明，用完即走）。
 *
 * 背景：从 AppWidget 的 PendingIntent 直接拉起第三方 App（天气 / 日历 / 时钟）时，
 * Flyme 会把它当成「后台关联启动」，每次都弹「是否打开 XX」确认框，很烦人。
 *
 * 做法：插件的 PendingIntent 先打开本 Activity —— 它是本 App 的前台页面，
 * 用户点击已被视为「前台交互」；再由本页 startActivity 目标 App，属于正常前台启动，
 * 不再触发关联启动拦截。目标不存在则回落 MainActivity，绝不空指针崩溃。
 */
class WidgetLaunchActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PACKAGE = "target_package"
        private const val TAG = "WidgetLaunch"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = intent.getStringExtra(EXTRA_PACKAGE)
        var launched = false
        if (!target.isNullOrBlank()) {
            launched = runCatching {
                packageManager.getLaunchIntentForPackage(target)?.let { i ->
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                    true
                } ?: false
            }.getOrElse {
                Log.w(TAG, "拉起 $target 失败: ${it.message}")
                false
            }
        }
        if (!launched) {
            // 目标 App 没装 / 解析失败：回落到本 App 首页，不让用户点了没反应
            runCatching {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                )
            }
        }
        finish()
        // 关掉转场动画，避免透明页闪一下
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
