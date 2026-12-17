package com.xiaoyu.trainlive.backup

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置备份与恢复：把 App 的各个 SharedPreferences 文件导出为 JSON，或从中恢复。
 *
 * 设计思路（按 prefs 文件整包导出/导入、按组勾选）参考开源项目 FlymeStatusBarSizer
 * 的 ConfigBackup，作者 shenymo，MIT License，Copyright (c) 2026 shenymo：
 *   https://github.com/shenymo/FlymeStatusBarSizer
 * 本实现为独立 Kotlin 重写，未复制其源代码；详见 THIRD_PARTY_NOTICES.md。
 *
 * 只处理用户配置数据，不备份通知归档（那是 SQLite）与诊断日志。
 * 值类型完整保留：boolean / string / stringSet / int / long / float。
 */
object ConfigBackup {

    data class Group(val prefName: String, val label: String, val keys: Set<String>)

    /** 可备份的 prefs 分组：尽量只列用户配置，排除纯运行态/缓存 */
    val GROUPS = listOf(
        Group("trainlive_prefs", "行程数据（车票 / 航班 / 提醒）", emptySet()),
        Group("trainlive_pickups", "取件记录", emptySet()),
        Group("trainlive_scene_switch", "提醒场景开关", emptySet()),
        Group("trainlive_nav_switch", "高德导航开关", emptySet()),
        Group("trainlive_extra_switches", "扩展实况开关", emptySet()),
        Group("trainlive_welcome", "上手引导状态", emptySet()),
    )

    private fun sp(context: Context, name: String): SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** 导出选定分组；返回可直接写文件的 JSON 文本 */
    fun export(context: Context, selectedPrefNames: Set<String>): String {
        val root = JSONObject().apply {
            put("format", "trainlive-config-backup")
            put("version", 1)
        }
        val groups = JSONObject()
        GROUPS.filter { it.prefName in selectedPrefNames }.forEach { g ->
            val values = JSONObject()
            val all = sp(context, g.prefName).all
            all.forEach { (key, value) ->
                // 每个值带类型标记，避免 JSONObject 把 Int/Long/Float 都读成 Double 而丢精度
                when (value) {
                    is Boolean -> values.put(key, "b:$value")
                    is String -> values.put(key, "s:$value")
                    is Set<*> -> {
                        val arr = JSONArray()
                        value.forEach { arr.put(it.toString()) }
                        values.put(key, "t:$arr")
                    }
                    is Int -> values.put(key, "i:$value")
                    is Long -> values.put(key, "l:$value")
                    is Float -> values.put(key, "f:$value")
                }
            }
            groups.put(g.prefName, values)
        }
        root.put("groups", groups)
        return root.toString(2)
    }

    /** 校验备份文件格式，返回可读的分组名列表；非法抛 IllegalArgumentException */
    fun inspect(raw: String): List<String> {
        val root = runCatching { JSONObject(raw) }
            .getOrElse { throw IllegalArgumentException("不是合法的 JSON") }
        if (root.optString("format") != "trainlive-config-backup") {
            throw IllegalArgumentException("不是 TrainLive 配置备份文件")
        }
        val groups = root.optJSONObject("groups")
            ?: throw IllegalArgumentException("备份缺少配置内容")
        val names = mutableListOf<String>()
        groups.keys().forEach { name -> names.add(name) }
        if (names.isEmpty()) throw IllegalArgumentException("备份里没有可恢复的分组")
        return names
    }

    /**
     * 从备份恢复选定分组。
     * @return 实际恢复的键值对数量
     */
    fun restore(context: Context, raw: String, selectedPrefNames: Set<String>): Int {
        val root = JSONObject(raw)
        if (root.optString("format") != "trainlive-config-backup") return 0
        val groups = root.optJSONObject("groups") ?: return 0
        var restored = 0
        GROUPS.filter { it.prefName in selectedPrefNames }.forEach { g ->
            val values = groups.optJSONObject(g.prefName) ?: return@forEach
            val editor = sp(context, g.prefName).edit()
            values.keys().forEach { key ->
                val encoded = values.optString(key, "")
                when {
                    encoded.startsWith("b:") -> editor.putBoolean(key, encoded.substring(2).toBoolean())
                    encoded.startsWith("s:") -> editor.putString(key, encoded.substring(2))
                    encoded.startsWith("i:") -> editor.putInt(key, encoded.substring(2).toIntOrNull() ?: 0)
                    encoded.startsWith("l:") -> editor.putLong(key, encoded.substring(2).toLongOrNull() ?: 0L)
                    encoded.startsWith("f:") -> editor.putFloat(key, encoded.substring(2).toFloatOrNull() ?: 0f)
                    encoded.startsWith("t:") -> {
                        val set = linkedSetOf<String>()
                        runCatching {
                            val arr = JSONArray(encoded.substring(2))
                            for (i in 0 until arr.length()) set.add(arr.optString(i))
                        }
                        editor.putStringSet(key, set)
                    }
                }
            }
            editor.apply()
            restored += values.length()
        }
        return restored
    }
}
