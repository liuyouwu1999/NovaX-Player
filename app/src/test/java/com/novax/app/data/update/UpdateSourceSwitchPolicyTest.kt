package com.novax.app.data.update

import android.app.DownloadManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PENDING = DownloadManager.STATUS_PENDING
private const val RUNNING = DownloadManager.STATUS_RUNNING
private const val PAUSED = DownloadManager.STATUS_PAUSED
private const val SUCCESSFUL = DownloadManager.STATUS_SUCCESSFUL
private const val FAILED = DownloadManager.STATUS_FAILED

/**
 * 换源判定（spec 2026-11-24 §4.2）：全状态矩阵——报错立即换；源在干活时，尚未出数据看「停滞」、
 * 已有进度只看「卡死」；源没在干活（离线排队/等网络/等 Wi-Fi/省电/未知暂停）一律不换
 */
class UpdateSourceSwitchPolicyTest {

    private fun st(status: Int, reason: Int = 0, bytesSoFar: Long = 0) =
        UpdateDmState(status, bytesSoFar, 100, null, reason)

    private fun switch(
        status: Int,
        reason: Int = 0,
        bytesSoFar: Long = 0,
        stalled: Boolean = false,
        stuck: Boolean = false,
    ) = UpdateSourceSwitchPolicy.shouldSwitch(st(status, reason, bytesSoFar), stalled = stalled, stuck = stuck)

    @Test fun `下载器报失败立即换源 不论进度`() {
        assertTrue(switch(FAILED))
        assertTrue(switch(FAILED, bytesSoFar = 40_000))
        assertTrue(switch(FAILED, bytesSoFar = 40_000, stalled = true, stuck = true))
    }

    @Test fun `尚未出数据的进行中 停滞才换源`() {
        assertTrue(switch(RUNNING, stalled = true))
        assertFalse(switch(RUNNING))
        // 只卡死未停滞的口径不存在（卡死必先停滞）；stuck 单独为真而 stalled 为假时以 stalled 为准
        assertFalse(switch(RUNNING, stuck = true))
    }

    @Test fun `尚未出数据的等重试暂停 停滞则换源`() {
        // AOSP：连接失败/5xx 不立即报错而是自行退避重试（5 次、首次 ≥30s）——按停滞换源，不等它
        val reason = DownloadManager.PAUSED_WAITING_TO_RETRY
        assertTrue(switch(PAUSED, reason, stalled = true))
        assertFalse(switch(PAUSED, reason))
    }

    @Test fun `已有进度后短暂停滞不换源 交给系统下载器断点续传`() {
        val progress = 40_000L
        assertFalse(switch(RUNNING, bytesSoFar = progress, stalled = true))
        assertFalse(switch(PAUSED, DownloadManager.PAUSED_WAITING_TO_RETRY, bytesSoFar = progress, stalled = true))
    }

    @Test fun `已有进度后长时间无进展才换源 防半死的源`() {
        // 每次重试都能挤出一点字节的源，系统下载器的失败计数会被清零、永不报失败——只能靠「卡死」兜底
        val progress = 40_000L
        assertTrue(switch(RUNNING, bytesSoFar = progress, stalled = true, stuck = true))
        assertTrue(switch(PAUSED, DownloadManager.PAUSED_WAITING_TO_RETRY, bytesSoFar = progress, stalled = true, stuck = true))
    }

    @Test fun `排队中一律不换源 离线时下载任务不启动会一直停在排队`() {
        assertFalse(switch(PENDING, stalled = true))
        assertFalse(switch(PENDING, bytesSoFar = 40_000, stalled = true, stuck = true))
    }

    @Test fun `等网络等WiFi省电与未知暂停 停滞卡死也不换源`() {
        // 4=省电排队、5=未知暂停：DownloadManager 里是 @hide 常量，公开 SDK 无符号名，按数值钉
        val reasons = intArrayOf(
            DownloadManager.PAUSED_WAITING_FOR_NETWORK,
            DownloadManager.PAUSED_QUEUED_FOR_WIFI,
            4,
            5,
            0, // 厂商实现未给原因
        )
        for (r in reasons) {
            assertFalse("reason=$r 不应换源", switch(PAUSED, r, stalled = true))
            assertFalse("reason=$r 有进度更不应换源", switch(PAUSED, r, bytesSoFar = 40_000, stalled = true, stuck = true))
        }
    }

    @Test fun `成功态不触发换源`() {
        assertFalse(switch(SUCCESSFUL, stalled = true, stuck = true))
    }
}
