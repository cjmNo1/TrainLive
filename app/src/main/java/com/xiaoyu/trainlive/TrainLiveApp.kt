package com.xiaoyu.trainlive

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.xiaoyu.trainlive.notification.ChargingLive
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

    private lateinit var chargingLive: ChargingLive
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 电量广播极频繁，任何意外都不能把进程带崩
            runCatching { chargingLive.onBattery(intent) }
                .onFailure { Log.w("TrainLiveApp", "充电实况刷新失败: ${it.message}") }
        }
    }

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
        // 充电实况：动态注册（BATTERY_CHANGED 不允许 Manifest 静态注册）。
        // 注册后 sticky 广播会立刻回送当前电量，进程重建时能自动恢复显示。
        chargingLive = ChargingLive(this)
        charging = chargingLive
        runCatching {
            registerReceiver(
                batteryReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                },
            )
            chargingLive.refresh()
        }.onFailure { Log.w("TrainLiveApp", "注册电量监听失败: ${it.message}") }
    }

    companion object {
        /** 供首页开关即时启停充电实况 */
        lateinit var charging: ChargingLive
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = Log.getStackTraceString(error)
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
