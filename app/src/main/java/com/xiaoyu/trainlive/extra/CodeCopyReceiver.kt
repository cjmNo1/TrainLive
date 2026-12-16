package com.xiaoyu.trainlive.extra

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 验证码 / 取件码实况卡片的点击接收器：
 *  - 复制：把当前码写到剪贴板（验证码卡 + 取件卡「点按复制」）
 *  - 已取件：带 batchId，把某批取件码归档并刷新常驻通知
 *  - 查看全部：打开 App 并跳到行程页的取件记录区
 */
class CodeCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_COPY -> CodeLiveManager.copyCurrent(context)
            ACTION_PICKED -> {
                val batchId = intent.getStringExtra(EXTRA_BATCH_ID).orEmpty()
                CodeLiveManager.markPicked(context, batchId)
            }
            ACTION_PICK_ALL -> CodeLiveManager.markAllPicked(context)
            ACTION_OPEN_RECORDS -> CodeLiveManager.openRecords(context)
        }
    }

    companion object {
        const val ACTION_COPY = "com.xiaoyu.trainlive.extra.COPY_CODE"
        const val ACTION_PICKED = "com.xiaoyu.trainlive.extra.PICKED"
        const val ACTION_PICK_ALL = "com.xiaoyu.trainlive.extra.PICK_ALL"
        const val ACTION_OPEN_RECORDS = "com.xiaoyu.trainlive.extra.OPEN_RECORDS"
        const val EXTRA_BATCH_ID = "batch_id"

        fun copyIntent(context: Context): PendingIntent = pending(
            context, 1,
            Intent(context, CodeCopyReceiver::class.java).setAction(ACTION_COPY),
        )

        fun pickedIntent(context: Context, batchId: String, requestCode: Int): PendingIntent = pending(
            context, requestCode,
            Intent(context, CodeCopyReceiver::class.java).setAction(ACTION_PICKED)
                .putExtra(EXTRA_BATCH_ID, batchId),
        )

        fun pickAllIntent(context: Context): PendingIntent = pending(
            context, 2,
            Intent(context, CodeCopyReceiver::class.java).setAction(ACTION_PICK_ALL),
        )

        fun openRecordsIntent(context: Context): PendingIntent = pending(
            context, 3,
            Intent(context, CodeCopyReceiver::class.java).setAction(ACTION_OPEN_RECORDS),
        )

        private fun pending(context: Context, req: Int, intent: Intent): PendingIntent =
            PendingIntent.getBroadcast(
                context.applicationContext, req, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
