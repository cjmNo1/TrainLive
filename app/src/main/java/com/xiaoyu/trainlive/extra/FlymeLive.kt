package com.xiaoyu.trainlive.extra

import android.app.Notification
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log

/**
 * Flyme 实况协议的公共小工具：可用性检测、颜色、取包名、通知正文提取。
 *
 * 协议本身和 [com.xiaoyu.trainlive.nav.NavLiveCapsule] 一致：
 * 往 Notification extras 里塞 notification.live.* 这一组 Bundle。
 */
object FlymeLive {
    private const val TAG = "FlymeLive"

    val PRIMARY_LIGHT = Color.parseColor("#FF16181C")
    val PRIMARY_DARK = Color.WHITE
    val SECONDARY_LIGHT = Color.parseColor("#FF5A6068")
    val SECONDARY_DARK = Color.parseColor("#FFB9BEC6")
    val TERTIARY_LIGHT = Color.parseColor("#FF8A9098")
    val TERTIARY_DARK = Color.parseColor("#FF9AA1AA")

    fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    fun isNight(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (mode == Configuration.UI_MODE_NIGHT_YES) return true
        val byManager = runCatching {
            val um = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
            um.nightMode == UiModeManager.MODE_NIGHT_YES
        }.getOrDefault(false)
        if (byManager) return true
        return runCatching {
            Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1) == 2
        }.getOrDefault(false)
    }

    fun primary(context: Context): Int = if (isNight(context)) PRIMARY_DARK else PRIMARY_LIGHT
    fun secondary(context: Context): Int = if (isNight(context)) SECONDARY_DARK else SECONDARY_LIGHT
    fun tertiary(context: Context): Int = if (isNight(context)) TERTIARY_DARK else TERTIARY_LIGHT

    /** 和 LiveCapsule / NavLiveCapsule 同一套判定：Flyme 11+、有权限、系统实况总开关开着 */
    fun isAvailable(context: Context): Boolean {
        if (!Build.MANUFACTURER.equals("meizu", ignoreCase = true)) return false
        val flyme = Build.DISPLAY?.let {
            Regex("""Flyme\s*([0-9]+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } ?: -1
        if (flyme < 11) return false
        if (context.checkSelfPermission("flyme.permission.READ_NOTIFICATION_LIVE_STATE")
            != PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val call = context.contentResolver.call(
                Uri.parse("content://com.android.systemui.notification.provider"),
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

    /** 应用名：取不到就退回包名，至少不是空白 */
    fun appLabel(context: Context, pkg: String): String {
        if (pkg.isNullOrBlank()) return ""
        return runCatching {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
    }

    /** 通知标题（单行） */
    fun titleOf(n: Notification): String {
        val ex = n.extras ?: return ""
        return ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
    }

    /** 通知正文：text / bigText / textLines 取最完整的那一份 */
    fun bodyOf(n: Notification): String {
        val ex = n.extras ?: return ""
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString(" ") { it.toString().trim() }.orEmpty()
        return when {
            lines.isNotBlank() -> lines
            bigText.isNotBlank() -> bigText
            else -> text
        }.trim()
    }

    fun fullText(n: Notification): String =
        listOf(titleOf(n), bodyOf(n)).filter { it.isNotBlank() }.joinToString(" ")
}
