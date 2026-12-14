package com.xiaoyu.trainlive.net

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 检查 GitHub 上的最新 Release —— 关于页「检查更新」用。
 *
 * 只读一个公开接口，不带账号、不带 token：
 *   GET https://api.github.com/repos/cjmNo1/TrainLive/releases/latest
 *
 * 未登录的限额是每小时 60 次，只有手动点按钮才会触发，正常用不到。
 * 全程失败都收敛成 [Result.Failed]，由界面提示「检查失败」，不影响其它功能。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val OWNER_REPO = "cjmNo1/TrainLive"
    private const val API = "https://api.github.com/repos/$OWNER_REPO/releases/latest"

    /** 打不开 API 时给用户一个手动的兜底地址 */
    const val RELEASES_PAGE = "https://github.com/$OWNER_REPO/releases/latest"

    private const val UA = "TrainLive-Android"

    sealed class Result {
        /** 本地已经是最新（或比线上还新，比如自己编译的） */
        data object UpToDate : Result()
        data class Newer(val info: UpdateInfo) : Result()
        data class Failed(val message: String) : Result()
    }

    data class UpdateInfo(
        /** 去掉前缀 v 的版本号，例如 1.18.0 */
        val version: String,
        /** 原始 tag，例如 v1.18.0 */
        val tag: String,
        /** Release 说明正文（Markdown 原文） */
        val notes: String,
        /** Release 页面地址 */
        val pageUrl: String,
        /** 第一个 .apk 资产的直链；没有资产时为 null */
        val apkUrl: String?,
        /** apk 字节数，未知为 0 */
        val apkSize: Long,
        /** 发布时间，形如 2026-12-14 */
        val publishedAt: String,
    )

    /**
     * 查一次最新 Release。
     *
     * @param localVersion 本地 versionName，例如 1.17.2
     */
    fun check(localVersion: String): Result {
        return try {
            val body = get(API) ?: return Result.Failed("网络不通，检查一下连接")
            parse(body, localVersion)
        } catch (t: Throwable) {
            Log.w(TAG, "检查更新失败", t)
            // 系统抛的 IOException 都是英文，别直接丢给用户看
            val msg = when {
                t is java.io.IOException -> "连不上 GitHub，检查网络后重试"
                t.message.isNullOrBlank() -> "检查失败"
                else -> t.message!!
            }
            Result.Failed(msg)
        }
    }

    private fun parse(body: String, localVersion: String): Result {
        val o = JSONObject(body)
        // latest 接口正常情况下不会返回草稿/预发布，保险再挡一次
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return Result.UpToDate

        val tag = o.optString("tag_name").trim()
        if (tag.isEmpty()) return Result.Failed("没有读到版本号")
        val remote = tag.trimStart('v', 'V')

        if (compare(remote, localVersion) <= 0) return Result.UpToDate

        // 资产里挑第一个 apk
        var apkUrl: String? = null
        var apkSize = 0L
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                apkUrl = a.optString("browser_download_url").takeIf { it.isNotBlank() }
                apkSize = a.optLong("size")
                break
            }
        }

        return Result.Newer(
            UpdateInfo(
                version = remote,
                tag = tag,
                notes = o.optString("body").trim(),
                pageUrl = o.optString("html_url").takeIf { it.isNotBlank() } ?: RELEASES_PAGE,
                apkUrl = apkUrl,
                apkSize = apkSize,
                publishedAt = formatDate(o.optString("published_at")),
            )
        )
    }

    /**
     * 按「.」切段比数字：1.10.0 > 1.9.3。
     * 段内非数字部分（1.17.2-beta）只取前导数字，避免字符串比较把 beta 当更大。
     */
    fun compare(a: String, b: String): Int {
        val sa = a.split('.')
        val sb = b.split('.')
        for (i in 0 until maxOf(sa.size, sb.size)) {
            val na = sa.getOrNull(i)?.let { leadInt(it) } ?: 0
            val nb = sb.getOrNull(i)?.let { leadInt(it) } ?: 0
            if (na != nb) return if (na > nb) 1 else -1
        }
        return 0
    }

    private fun leadInt(s: String): Int {
        val digits = s.takeWhile { it.isDigit() }
        return digits.toIntOrNull() ?: 0
    }

    private fun formatDate(iso: String): String = runCatching {
        if (iso.isBlank()) return ""
        // 个别情况下带毫秒（2026-12-14T06:40:11.000Z），截到秒，免得解析失败
        val head = if (iso.length >= 19) iso.substring(0, 19) else iso
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val d: Date = f.parse(head) ?: return ""
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(d)
    }.getOrDefault("")

    /** 大小显示：6.34 MB / 812 KB */
    fun sizeText(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} KB"
    }

    private fun get(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = conn.responseCode
            if (code != 200) {
                Log.w(TAG, "HTTP $code $url")
                val msg = when (code) {
                    403, 429 -> "查得太频繁了，过一会儿再试"
                    404 -> "还没有发布过版本"
                    else -> "检查失败（HTTP $code）"
                }
                throw IllegalStateException(msg)
            }
            return BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
