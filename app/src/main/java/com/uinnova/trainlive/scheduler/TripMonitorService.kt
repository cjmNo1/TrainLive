package com.uinnova.trainlive.scheduler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import com.uinnova.trainlive.R
import com.uinnova.trainlive.data.CalendarRepository
import com.uinnova.trainlive.data.SceneSwitch
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripKind
import com.uinnova.trainlive.data.TripPrefs
import com.uinnova.trainlive.data.TripStatus
import com.uinnova.trainlive.data.TripStore
import com.uinnova.trainlive.notification.LiveCapsule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 限时前台服务：只在「行程展示窗口」内运行。
 *
 * 由精确闹钟唤醒（TripAlarmScheduler），窗口内每 10 秒检测一次状态变化；
 * 只有关键节点（检票/发车/晚点等）变化才 notify 刷新胶囊，平时静止常驻。
 * 一旦没有活跃行程（到站或全部结束），立即 stopSelf() + 释放 WakeLock。
 */
class TripMonitorService : Service() {

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.IO + job)
    private lateinit var capsule: LiveCapsule
    private lateinit var repo: CalendarRepository
    private var wakeLock: PowerManager.WakeLock? = null
    private var idleTicks = 0

    companion object {
        private const val TAG = "TripMonitor"
        private const val FG_CHANNEL_ID = "trip_monitor_fg"
        private const val FG_NOTIFICATION_ID = 4001
        private const val TICK_MS = 10_000L
        private const val MAX_IDLE_TICKS = 6 // 连续 6 次（1 分钟）无行程就自停，容错闹钟抖动

        fun start(context: Context) {
            val intent = Intent(context, TripMonitorService::class.java)
            context.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        TripStore.init(applicationContext)
        capsule = LiveCapsule(this)
        repo = CalendarRepository(this)
        createFgChannel()
        startForeground(FG_NOTIFICATION_ID, buildFgNotification())
        acquireWakeLock()
        Log.d(TAG, "限时服务启动（窗口内刷新，结束自停）")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scope.launch {
            while (isActive) {
                try {
                    val keepRunning = tick()
                    if (!keepRunning) {
                        idleTicks++
                        if (idleTicks >= MAX_IDLE_TICKS) {
                            Log.d(TAG, "连续 $idleTicks 次无活跃行程，停止服务并释放 WakeLock")
                            capsule.cancel()
                            TripAlarmScheduler.rescheduleAll(applicationContext)
                            stopSelf()
                            return@launch
                        }
                    } else {
                        idleTicks = 0
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "扫描异常: ${e.message}")
                }
                delay(TICK_MS)
            }
        }
        return START_STICKY
    }

    /**
     * 单次扫描 + 刷新。
     * @return true 表示存在活跃行程（需继续轮询），false 表示当前无行程
     */
    private fun tick(): Boolean {
        if (checkSelfPermission(android.Manifest.permission.READ_CALENDAR)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "无 READ_CALENDAR 权限，跳过")
            return false
        }

        TripStore.cleanExpired()
        val trip = findActiveTrip()
        if (trip == null) {
            capsule.cancel()
            Log.d(TAG, "无活跃行程")
            return false
        }

        val merged = TripStore.merge(trip)
        val title = buildTitle(trip)
        val subtitle = buildSubtitle(trip, merged.seat, merged.gate, merged.note, merged.delayMinutes)
        val countdown = buildCountdown(trip, merged.status)

        // 到站/落地/停运：胶囊消失
        capsule.show(
            title = title,
            subtitle = subtitle,
            countdown = countdown,
            statusColor = merged.status.color,
            arrived = merged.status.isFinished,
        )
        Log.d(TAG, "刷新胶囊: $title [$subtitle][$countdown] src=${merged.fromSource}")
        return true
    }

    /** 同时查系统日历与识屏抓拍的行程，过滤掉已关闭的场景 */
    private fun findActiveTrip(): Trip? {
        val now = System.currentTimeMillis()
        val candidates = mutableListOf<Trip>()
        repo.findActiveTrip(now)?.let { candidates.add(it) }
        candidates.addAll(com.uinnova.trainlive.data.TripPrefs.loadCapturedTrips(this))
        return candidates
            .filter { SceneSwitch.isEnabled(it.kind, this) }
            .firstOrNull { it.isActive(now) }
    }

    /** 第一行：车次 + 区间（简约，去掉多余空格） */
    private fun buildTitle(trip: Trip): String =
        if (trip.fromStation.isNotBlank() && trip.toStation.isNotBlank()) {
            "${trip.trainNo} ${trip.fromStation}→${trip.toStation}"
        } else {
            "${trip.trainNo} 行程"
        }

    /**
     * 第二行：座位号 + 检票口/登机口 + 备注（简约、信息密度高）。
     * 座位号放最前，用户一眼能看到；没有则只剩检票口。
     */
    private fun buildSubtitle(
        trip: Trip,
        liveSeat: String,
        liveGate: String,
        note: String,
        delayMinutes: Int,
    ): String {
        val isFlight = Regex("""^[A-Z]{2}\d""").matches(trip.trainNo)
        val gateLabel = if (isFlight) "登机口" else "检票口"
        val seat = liveSeat.ifBlank { trip.seat }
        val gate = liveGate.ifBlank { trip.gate }
        return buildString {
            if (seat.isNotBlank()) append(seat)
            if (gate.isNotBlank()) {
                if (isNotBlank()) append(" · ")
                append("$gateLabel $gate")
            }
            if (note.isNotBlank()) {
                if (isNotBlank()) append(" · ")
                append(note)
            } else if (delayMinutes > 0) {
                if (isNotBlank()) append(" · ")
                append("晚点${delayMinutes}分")
            }
            if (isEmpty()) append("行程进行中")
        }
    }

    /** 第三行大字：关键节点状态文案 / 静态发车时刻（不做周期倒计时） */
    private fun buildCountdown(trip: Trip, status: TripStatus): String {
        val isFlight = Regex("""^[A-Z]{2}\d""").matches(trip.trainNo)
        val departureWord = if (isFlight) "起飞" else "发车"
        when (status) {
            TripStatus.CHECKING -> return "正在检票 · 请尽快进站"
            TripStatus.BOARDING -> return "正在登机 · 请尽快前往登机口"
            TripStatus.CHECKIN -> return "值机中 · 请提前办理"
            TripStatus.SECURITY -> return "已过安检 · 前往登机口"
            TripStatus.DEPARTED, TripStatus.TAKEOFF ->
                return if (isFlight) "航班已起飞" else "列车已发车 · 途中"
            TripStatus.ARRIVED, TripStatus.LANDED ->
                return if (isFlight) "航班已到达" else "已到站"
            TripStatus.BAGGAGE -> return "已落地 · 前往行李转盘"
            TripStatus.CANCELLED -> return if (isFlight) "航班已取消" else "列车已停运"
            TripStatus.DELAYED -> {
                val base = "原定 ${hhmm(trip.departAt)} · "
                return "${base}${if (isFlight) "航班" else "列车"}延误"
            }
            else -> Unit
        }
        // 静态发车时刻，避免周期性刷新弹窗
        return "$departureWord ${hhmm(trip.departAt)}"
    }

    private fun hhmm(ts: Long): String =
        String.format("%02d:%02d", (ts / 3_600_000) % 24, (ts / 60_000) % 60)

    private fun acquireWakeLock() {
        val pm = getSystemService<PowerManager>()
        wakeLock = pm?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TrainLive::WindowWakeLock",
        )?.apply { acquire(10 * 60 * 1000L) } // 窗口最长 10 分钟持有，超时自动释放兜底
    }

    private fun createFgChannel() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            nm().createNotificationChannel(
                NotificationChannel(
                    FG_CHANNEL_ID,
                    getString(R.string.channel_foreground_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = getString(R.string.channel_foreground_desc) },
            )
        }
    }

    private fun buildFgNotification(): Notification =
        NotificationCompat.Builder(this, FG_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_train)
            .setContentTitle("行程实况运行中")
            .setContentText("行程窗口内显示车次、座位与状态，结束后自动停止")
            .setOngoing(true)
            .build()

    private fun nm(): NotificationManager = getSystemService<NotificationManager>()!!

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        job.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        capsule.cancel()
        Log.d(TAG, "服务销毁，WakeLock 已释放")
        super.onDestroy()
    }
}
