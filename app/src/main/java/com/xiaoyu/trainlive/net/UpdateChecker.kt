package com.xiaoyu.trainlive.net

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 检查 Gitee 上的最新 Release —— 关于页「检查更新」用。
 *
 * 只读一个公开接口，不带账号、不带 token：
 *   GET https://gitee.com/api/v5/repos/cjmNO1/train-live/releases?per_page=100
 *
 * Gitee 没有 releases/latest，且列表按时间正序返回，这里自己从正式版里挑版本号最大的。
 * 未登录有限限流，只有手动点按钮才会触发，正常用不到。
 * 全程失败都收敛成 [Result.Failed]，由界面提示「检查失败」，不影响其它功能。
 *
 * 「从 APK 产物文件名推断版本」这一思路参考开源项目 FlymeStatusBarSizer
 * （作者 shenymo，MIT License，Copyright (c) 2026 shenymo）：
 *   https://github.com/shenymo/FlymeStatusBarSizer
 * 作用：tag 可能被打错或格式不规范，APK 文件名（TrainLive-2.3.4.apk）才是真实产物版本。
 * 本实现为独立 Kotlin 重写，详见 THIRD_PARTY_NOTICES.md。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val OWNER_REPO = "cjmNO1/train-live"
    private const val API = "https://gitee.com/api/v5/repos/$OWNER_REPO/releases?per_page=100"

    /** 打不开 API 时给用户一个手动的兜底地址 */
    const val RELEASES_PAGE = "https://gitee.com/$OWNER_REPO/releases"

    /** 单个 Release 的网页地址 */
    private fun tagPage(tag: String) = "https://gitee.com/$OWNER_REPO/releases/tag/$tag"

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
                t is java.io.IOException -> "连不上 Gitee，检查网络后重试"
                t.message.isNullOrBlank() -> "检查失败"
                else -> t.message!!
            }
            Result.Failed(msg)
        }
    }

    private fun parse(body: String, localVersion: String): Result {
        val arr = JSONArray(body)
        // 列表里混着预发布和测试 tag（如 v2.2.0-beta），只挑纯版本号的正式版里最大的那个
        var best: JSONObject? = null
        var bestVer = ""
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("prerelease")) continue
            val tag = o.optString("tag_name").trim()
            if (tag.isEmpty() || tag.contains('-')) continue
            val v = tag.trimStart('v', 'V')
            if (best == null || compare(v, bestVer) > 0) {
                best = o
                bestVer = v
            }
        }
        if (best == null) return Result.Failed("还没有发布过版本")

        // 资产里挑第一个 apk（Gitee 自动附带的源码 zip/tar.gz 不算）
        var apkUrl: String? = null
        var apkSize = 0L
        var apkVersion: String? = null
        val assets = best.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                apkUrl = a.optString("browser_download_url").takeIf { it.isNotBlank() }
                apkSize = a.optLong("size")
                // 从产物名推断版本：TrainLive-2.3.4.apk → 2.3.4
                apkVersion = versionFromApkName(name)
                break
            }
        }

        // 优先用 APK 产物名里的版本（更可信），拿不到再退回 tag
        val effectiveVersion = apkVersion?.takeIf { it.isNotBlank() } ?: bestVer
        if (compare(effectiveVersion, localVersion) <= 0) return Result.UpToDate

        val tag = best.optString("tag_name").trim()
        return Result.Newer(
            UpdateInfo(
                version = effectiveVersion,
                tag = tag,
                notes = best.optString("body").trim(),
                pageUrl = tagPage(tag),
                apkUrl = apkUrl,
                apkSize = apkSize,
                publishedAt = formatDate(best.optString("created_at")),
            )
        )
    }

    /**
     * 从 APK 文件名里抠版本号：TrainLive-2.3.4.apk → 2.3.4。
     * 只认「点分隔的纯数字段」，避免把 test/beta 后缀或哈希当版本。
     * 抠不到返回 null，调用方退回 tag 版本。
     */
    private fun versionFromApkName(name: String): String? {
        val base = name.substringBeforeLast('.') // 去掉 .apk
        val m = Regex("(\\d+(?:\\.\\d+){1,3})").find(base) ?: return null
        return m.groupValues[1]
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

    private fun formatDate(iso: String): String {
        // Gitee 返回带时区偏移的 ISO 时间（2026-12-15T12:34:54+08:00），已是东八区，直接取日期段
        val head = iso.take(10)
        return if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(head)) head else ""
    }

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
            setRequestProperty("Accept", "application/json")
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
