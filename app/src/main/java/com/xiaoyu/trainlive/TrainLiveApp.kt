package com.xiaoyu.trainlive

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全局崩溃兜底。
 *
 * 之前用户装完 1.7.2 直接闪退，而启动路径上只有「读日历 → 解析行程」这一条线，
 * 靠远程猜太慢。这里把未捕获异常写到文件，并在**独立进程**（:crash）里把堆栈
 * 显示出来 —— 主进程已经死了，只有独立进程还能画界面，用户截个图就能定位。
 */
class TrainLiveApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // A 版主题：跟随系统深浅色，App 内所有语义色会自动切到 values-night
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        // 诊断缓冲先初始化：后面任何进程内组件写日志都要能落盘
        com.xiaoyu.trainlive.diag.Diag.init(this)
        // v2.4.5 一次性迁移：清掉旧版识屏在抢票页误抓的候选车次。
        // 只跑一次；短信/航班/演示/手动改过/日历行程都保留，被清的存备份可还原。
        try {
            val purged = com.xiaoyu.trainlive.data.TripPrefs.purgeOnceIfNeeded(this)
            if (purged > 0) {
                com.xiaoyu.trainlive.diag.Diag.log("迁移", "已清理 $purged 条识屏误抓行程（可在诊断页还原）")
            }
        } catch (e: Throwable) {
            android.util.Log.w("TrainLiveApp", "识屏误抓清理失败: ${e.message}")
        }
        installCrashHandler()
        // 时钟天气插件：冷启动时拉一次真实天气（过期才联网），并起分钟闹钟。
        // 权限未授予 / 无网络时 WeatherRepo 会静默跳过，完全不影响启动。
        refreshClockWeather()
        // 行程卡：开机即重画一次。App 更新后资源 id 重排， Flyme 桌面若仍缓存
        // 旧版 widget 视图，会显示「票头在、下半截空白」；这里主动推一版新视图。
        // 用 try 兜底，widget 重画失败绝不影响 App 启动。
        try {
            com.xiaoyu.trainlive.widget.TripWidgetProvider.refreshAll(this)
        } catch (t: Throwable) {
            android.util.Log.w("TrainLiveApp", "行程卡重画失败: ${t.message}")
        }
    }

    /** 冷启动 / 定位授权后调用：天气过期就拉，并重画插件 */
    fun refreshClockWeather() {
        try {
            if (com.xiaoyu.trainlive.widget.WeatherRepo.isStale(this)) {
                com.xiaoyu.trainlive.widget.WeatherRepo.refresh(this) { _ ->
                    com.xiaoyu.trainlive.widget.ClockWidgets.refreshAll(this)
                }
            }
            com.xiaoyu.trainlive.widget.ClockWidgets.scheduleNextTick(this)
        } catch (t: Throwable) {
            android.util.Log.w("TrainLiveApp", "天气初始化失败: ${t.message}")
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = Log.getStackTraceString(error)
                com.xiaoyu.trainlive.diag.Diag.log("崩溃", "${error.javaClass.simpleName}: ${error.message}")
                com.xiaoyu.trainlive.diag.Diag.log("崩溃", trace.lineSequence().take(12).joinToString(" ⏎ "))
                val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date())
                val head = buildString {
                    append(stamp).append('\n')
                    append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    append("  Android ").append(Build.VERSION.RELEASE)
                    append("  v").append(packageManager.getPackageInfo(packageName, 0).versionName)
                    append('\n')
                    append("thread: ").append(thread.name).append('\n')
                }
                runCatching {
                    File(filesDir, "last_crash.txt").writeText(head + trace)
                }
                // 独立进程展示，避免跟着主进程一起被杀
                val intent = Intent(this, CrashActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(CrashActivity.EXTRA_TRACE, head + trace)
                startActivity(intent)
            } catch (_: Throwable) {
                // 兜底逻辑本身不能再抛
            }
            // 给 CrashActivity 一点时间把界面画出来，再交回系统处理
            Thread {
                try {
                    Thread.sleep(1200)
                } catch (_: InterruptedException) {
                }
                previous?.uncaughtException(thread, error)
            }.start()
        }
    }
}
