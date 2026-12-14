package com.xiaoyu.trainlive.extra

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 验证码卡片点按 → 复制当前验证码 / 取件码 */
class CodeCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_COPY) CodeLiveManager.copyCurrent(context)
    }

    companion object {
        const val ACTION_COPY = "com.xiaoyu.trainlive.extra.COPY_CODE"
    }
}
