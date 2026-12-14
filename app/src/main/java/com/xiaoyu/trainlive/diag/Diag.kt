package com.xiaoyu.trainlive.diag

import android.content.Context
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 抓取链路诊断缓冲区。
 *
 * 为什么要有：识屏/通知这条路原来每一步失败都是静默 return ——
 * 包名没命中白名单不记、文字为空不记、解析不出来不记、被场景开关拦掉也不记，
 * 于是「装到另一台手机上不行」时完全无从下手（那台机器又没连 adb）。
 *
 * 这里把每个决策点都记成一行，落在本机 SharedPreferences 里，
 * App 内的诊断页直接摊开给用户看，也能一键复制/分享出来。
 *
 * 只记诊断，不参与任何业务逻辑；写失败一律吞掉，绝不因为它崩掉主流程。
 */
object Diag {

    private const val NAME = "trainlive_diag"
    private const val KEY_LOG = "log"
    private const val MAX = 160
    private const val MAX_MSG = 700

    /** 见过的所有通知包名（含未命中白名单的）——用来发现 12306 在别的 ROM 上的真实包名 */
    private const val KEY_PKGS = "pkgs"
    private const val MAX_PKGS = 120

    private val buf = ArrayDeque<String>()
    private val pkgs = linkedSetOf<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA)
    private var ctx: Context? = null
    private val lock = Any()

    fun init(c: Context) {
        if (ctx != null) return
        val app = c.applicationContext
        ctx = app
        synchronized(lock) {
            if (buf.isEmpty()) {
                app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                    .getString(KEY_LOG, null)
                    ?.lineSequence()?.filter { it.isNotBlank() }?.forEach { buf.addLast(it) }
            }
            if (pkgs.isEmpty()) {
                app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                    .getStringSet(KEY_PKGS, null)?.forEach { pkgs.add(it) }
            }
        }
    }

    /** 记一行。tag 用短词，方便在窄屏上一眼扫（读屏 / 通知 / 短信 / 事件 / 服务） */
    fun log(tag: String, msg: String) {
        synchronized(lock) {
            // SimpleDateFormat 非线程安全：必须和下面的写缓冲放在同一把锁内，
            // 否则 worker 线程(收帧)与主线程(通知)并发调用会崩。
            val line = "${fmt.format(Date())} [$tag] ${msg.replace("\n", " ⏎ ").take(MAX_MSG)}"
            buf.addLast(line)
            while (buf.size > MAX) buf.removeFirst()
            val app = ctx ?: return
            runCatching {
                app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_LOG, buf.joinToString("\n")).apply()
            }
        }
    }

    /** 记录一个见过的通知包名（只留前 MAX_PKGS 个，防止刷爆） */
    fun seenPackage(pkg: String) {
        synchronized(lock) {
            if (pkgs.size >= MAX_PKGS || !pkgs.add(pkg)) return
            val app = ctx ?: return
            runCatching {
                app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                    .edit().putStringSet(KEY_PKGS, pkgs.toSet()).apply()
            }
        }
    }

    fun packages(): List<String> = synchronized(lock) { pkgs.toList().sorted() }

    fun lines(): List<String> = synchronized(lock) { buf.toList() }

    fun dump(): String = lines().joinToString("\n")

    fun clear() {
        synchronized(lock) {
            buf.clear()
            val app = ctx ?: return
            runCatching {
                app.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
                    .remove(KEY_LOG).apply()
            }
        }
    }
}
