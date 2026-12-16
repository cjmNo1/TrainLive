package com.xiaoyu.trainlive.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 取件码「待取清单 + 取件记录」的本地持久化。
 *
 * 一条取件通知 = 一个批次（batch），一个批次可能含多个码（菜鸟驿站一次多个包裹）。
 * 与验证码不同：取件码常驻、按批次聚合、点「已取件」才归档，所以要存下来跨进程/重启。
 *
 * 用 SharedPreferences 存分隔字符串，不引第三方 JSON 库（与 [TripPrefs] 同一套做法）。
 */
object PickupStore {
    private const val NAME = "trainlive_pickups"
    private const val KEY_BATCHES = "batches"
    private const val SEP = "\u001f"       // 单元分隔符，正常文本不会出现
    private const val CODE_SEP = "\u001e"  // 码列表分隔符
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

    private fun enc(vararg fields: Any?): String =
        // 只替换 SEP（字段分隔）；CODE_SEP 是 codes[] 内部的分隔符，不能动，否则多个码会被粘成一个
        fields.joinToString(SEP) { (it?.toString() ?: "").replace(SEP, " ") }

    /**
     * 批次 id：来源 + 排序后的码集合。同一批通知重复推送（系统重发/锁屏刷新）算同一条，
     * 只更新时间不新增；码相同但来源不同（两个驿站恰好同码）视为不同批次。
     */
    fun batchId(codes: Collection<String>, source: String): String =
        "$source|${codes.sorted().joinToString(",")}"

    fun load(context: Context): List<Batch> =
        (sp(context).getStringSet(KEY_BATCHES, emptySet()) ?: emptySet()).mapNotNull { raw ->
            val p = raw.split(SEP)
            if (p.size < 5) null else try {
                Batch(
                    id = p[0],
                    codes = p[1].split(CODE_SEP).filter { it.isNotEmpty() },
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

    private fun save(batches: Collection<Batch>, context: Context) {
        val set = batches.map { b ->
            enc(b.id, b.codes.joinToString(CODE_SEP), b.source, b.store,
                b.receivedAt, if (b.picked) "1" else "0", b.pickedAt)
        }.toSet()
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
