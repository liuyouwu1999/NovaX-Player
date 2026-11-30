package com.novax.app.data.update

import android.app.DownloadManager

/**
 * 换源判定（spec 2026-11-24 §4.2）：当前下载是否应当放弃、换下一个源。
 * 只在「还有下一个源」时由调用方询问——末源（官方直连）不换，保持系统下载器自带重试的现状行为。
 *
 * [stalled] = 已下载字节数 ≥ 20s 没有增长；[stuck] = 已下载字节数 ≥ 5 分钟没有增长。
 */
object UpdateSourceSwitchPolicy {

    fun shouldSwitch(state: UpdateDmState, stalled: Boolean, stuck: Boolean): Boolean = when {
        state.status == DownloadManager.STATUS_FAILED -> true
        // 源没在干活：等网络/等 Wi-Fi/省电排队/未知暂停，以及尚未起跑的排队。离线时下载任务根本不启动，
        // 会一直停在 PENDING——换源无济于事（换了只会白白耗掉镜像、落到慢的直连），交给系统下载器自行恢复
        !isSourceActive(state) -> false
        // 尚未交出数据：停滞即换。系统下载器对连接失败/5xx 不立即报错而是自行退避重试
        //（AOSP：5 次、首次 ≥30s）——按停滞换源，不等它
        state.bytesSoFar <= 0 -> stalled
        // 已有进度：只防「半死」。每次重试都能挤出一点字节的源，系统下载器的失败计数会被清零、永不报失败，
        // 不设兜底就会永远卡在某个百分比。但 30 秒级的任务时限暂停、一两次瞬时断流都不该丢掉已有进度从零
        // 重下，所以用宽松的 [stuck] 阈值（实测短暂断流约 4 分钟内由系统续传自愈）
        else -> stuck
    }

    /**
     * 源正在干活：进行中，或因自身错误在等系统下载器的退避重试。
     * 不在此列的状态（排队、等网络、等 Wi-Fi、省电、未知暂停）期间，调用方须给检测器 [UpdateStallDetector.reset]——
     * 计时只认「源在干活」的时长，否则离线恢复的瞬间第一拍就会因「距上次进度已很久」被误判。
     */
    fun isSourceActive(state: UpdateDmState): Boolean =
        state.status == DownloadManager.STATUS_RUNNING ||
            (state.status == DownloadManager.STATUS_PAUSED &&
                state.reason == DownloadManager.PAUSED_WAITING_TO_RETRY)
}

/**
 * 停滞检测：已下载字节数自上次变化起超过 [thresholdMs] 未再增长。
 * [nowMs] 须为单调钟（SystemClock.elapsedRealtime）——系统时间跳变不得误判。
 * 只应在「源在干活」期间喂入；其余期间调 [reset]，恢复后从下一拍重新建基线。
 */
class UpdateStallDetector(private val thresholdMs: Long) {

    private var lastBytes = -1L
    private var lastProgressAtMs: Long? = null

    /** 每次轮询喂入；true = 当前已停滞 */
    fun onPoll(bytesSoFar: Long, nowMs: Long): Boolean {
        if (bytesSoFar != lastBytes) {
            lastBytes = bytesSoFar
            lastProgressAtMs = nowMs
            return false
        }
        val since = lastProgressAtMs ?: return false
        return nowMs - since >= thresholdMs
    }

    /** 清零：下一次喂入重新建基线（不消耗时钟读数） */
    fun reset() {
        lastBytes = -1L
        lastProgressAtMs = null
    }
}
