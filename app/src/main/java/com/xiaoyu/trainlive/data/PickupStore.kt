package com.xiaoyu.trainlive.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 取件码「待取清单 + 取件记录」的本地持久化。
 *
 * 一条取件通知 = 一个批次（batch），一个批次可能含多个码（菜鸟驿站一次多个包裹）。
 * 与验证码不同：取件码常驻、按批次聚合、点「已取件」才归档，所以要存下来跨进程/重启。
 *
 * ── v2.3.5 存储格式升级 ──────────────────────────────────────
 * 原来每个批次用「单元分隔符 \u001f 拼接字段 + \u001e 拼接码列表」存字符串。
 * 这套做法踩过真实 bug：编码时误把 \u001e 也替换成空格，导致同批多码粘成一个；
 * 且追加字段要靠 p.size>=N 判断兼容，越堆越脆。
 * 现在改成 JSON（Android 内置 org.json，零新增依赖）：
 *  - 字段按名字存取，新增字段天然兼容，不再数下标；
 *  - 码是真正的数组，分隔符问题彻底消失；
 *  - 旧格式仍可读取（[parseLegacy]），首次写回即平滑迁移，用户数据不丢。
 * 对外 API 一个没动，UI 与抓取链路零改动。
 * ────────────────────────────────────────────────────────────
 */
object PickupStore {
    private const val NAME = "trainlive_pickups"
    private const val KEY_BATCHES = "batches"
    // 旧格式分隔符：仅用于兼容读取历史数据，不再用于写入
    private const val OLD_SEP = "\u001f"
    private const val OLD_CODE_SEP = "\u001e"
    private const val KEEP_DAYS = 7L

    data class Batch(
        val id: String,
        val codes: List<String>,
        val source: String,
        val store: String,
        val receivedAt: Long,
        val picked: Boolean = false,
        val pickedAt: Long = 0L,
    ) {
        val displayCodes: String get() = codes.joinToString("、")
    }

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun toJson(b: Batch): String = JSONObject().apply {
        put("id", b.id)
        put("codes", JSONArray().apply { b.codes.forEach { put(it) } })
        put("source", b.source)
        put("store", b.store)
        put("receivedAt", b.receivedAt)
        put("picked", if (b.picked) 1 else 0)
        put("pickedAt", b.pickedAt)
    }.toString()

    /** 兼容 v2.3.4 及更早的分隔字符串格式 */
    private fun parseLegacy(raw: String): Batch? {
        val p = raw.split(OLD_SEP)
        if (p.size < 5) return null
        return try {
            Batch(
                id = p[0],
                codes = p[1].split(OLD_CODE_SEP).filter { it.isNotEmpty() },
                source = p[2],
                store = p[3],
                receivedAt = p[4].toLongOrNull() ?: 0L,
                picked = if (p.size >= 6) p[5] == "1" else false,
                pickedAt = if (p.size >= 7) p[6].toLongOrNull() ?: 0L else 0L,
            )
        } catch (e: Throwable) {
            null
        }
    }

    private fun parse(raw: String): Batch? = runCatching {
        val o = JSONObject(raw)
        val codes = JSONArray()
        o.optJSONArray("codes")?.let { arr -> for (i in 0 until arr.length()) codes.put(arr.optString(i)) }
        Batch(
            id = o.optString("id"),
            codes = (0 until codes.length()).map { codes.optString(it) }.filter { it.isNotEmpty() },
            source = o.optString("source"),
            store = o.optString("store"),
            receivedAt = o.optLong("receivedAt"),
            picked = o.optInt("picked") == 1,
            pickedAt = o.optLong("pickedAt"),
        ).takeIf { it.id.isNotEmpty() }
    }.getOrNull() ?: parseLegacy(raw)

    /**
     * 批次 id：来源 + 排序后的码集合。同一批通知重复推送（系统重发/锁屏刷新）算同一条，
     * 只更新时间不新增；码相同但来源不同（两个驿站恰好同码）视为不同批次。
     */
    fun batchId(codes: Collection<String>, source: String): String =
        "$source|${codes.sorted().joinToString(",")}"

    fun load(context: Context): List<Batch> =
        (sp(context).getStringSet(KEY_BATCHES, emptySet()) ?: emptySet()).mapNotNull { parse(it) }

    private fun save(batches: Collection<Batch>, context: Context) {
        // 全部写回为 JSON：旧格式读进来后，第一次 save 就完成迁移
        val set = batches.map(::toJson).toSet()
        sp(context).edit().putStringSet(KEY_BATCHES, set).apply()
    }

    /** 收到一条取件通知：同批次去重（更新时间），否则新增。@return 是否发生变化 */
    fun addOrUpdate(
        codes: Collection<String>,
        source: String,
        store: String,
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val unique = codes.filter { it.isNotBlank() }.distinct()
        if (unique.isEmpty()) return false
        val id = batchId(unique, source)
        val current = load(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        return if (idx >= 0) {
            val old = current[idx]
            // 已归档的老批次又收到同码通知：视为重新待取（重新下单/再次提醒）
            val changed = old.picked || old.store != store || now - old.receivedAt > 60_000L
            if (changed) {
                current[idx] = old.copy(store = store, receivedAt = now, picked = false, pickedAt = 0L)
                save(current, context)
            }
            changed
        } else {
            current.add(Batch(id, unique, source, store, now))
            save(current, context)
            true
        }
    }

    /** 待取批次：未归档，按收到时间倒序（最新一批排最前，通知卡展开它） */
    fun pending(context: Context): List<Batch> =
        load(context).filterNot { it.picked }.sortedByDescending { it.receivedAt }

    /** 已取件历史：按归档时间倒序 */
    fun history(context: Context): List<Batch> =
        load(context).filter { it.picked }.sortedByDescending { it.pickedAt }

    fun markPicked(id: String, context: Context, now: Long = System.currentTimeMillis()) {
        val updated = load(context).map {
            if (it.id == id && !it.picked) it.copy(picked = true, pickedAt = now) else it
        }
        save(updated, context)
    }

    fun markAllPicked(context: Context, now: Long = System.currentTimeMillis()) {
        val updated = load(context).map {
            if (!it.picked) it.copy(picked = true, pickedAt = now) else it
        }
        save(updated, context)
    }

    /** 关闭取件码开关：清空待取（历史保留），通知随之撤掉 */
    fun clearPending(context: Context) {
        save(load(context).filter { it.picked }, context)
    }

    /** 清掉归档超过 7 天的历史，避免账本无限膨胀 */
    fun prune(context: Context, now: Long = System.currentTimeMillis()) {
        val keep = KEEP_DAYS * 24 * 3600_000L
        save(load(context).filter { !it.picked || now - it.pickedAt < keep }, context)
    }

    /** 待取批次里所有码拼起来（复制全部用） */
    fun allPendingCodes(context: Context): List<String> =
        pending(context).flatMap { it.codes }.distinct()
}
