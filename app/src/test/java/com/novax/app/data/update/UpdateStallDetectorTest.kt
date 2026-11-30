package com.novax.app.data.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 停滞检测（spec 2026-11-24 §4.2）：已下载字节数超过阈值未增长 */
class UpdateStallDetectorTest {

    private val detector = UpdateStallDetector(thresholdMs = 20_000)

    @Test fun `首次轮询建立基线 不判停滞`() {
        assertFalse(detector.onPoll(0, 0))
    }

    @Test fun `字节持续增长 永不判停滞`() {
        for (i in 0L..10L) {
            assertFalse("第 $i 次轮询不应判停滞", detector.onPoll(i * 1000, i * 60_000))
        }
    }

    @Test fun `字节不变 未到阈值不换 到阈值即换`() {
        detector.onPoll(500, 1_000)
        assertFalse(detector.onPoll(500, 20_999))   // 距上次进度 19.999s
        assertTrue(detector.onPoll(500, 21_000))    // 恰过阈值
        assertTrue(detector.onPoll(500, 25_000))    // 持续停滞
    }

    @Test fun `字节回退也算新进度 重新计时`() {
        detector.onPoll(500, 0)
        assertTrue(detector.onPoll(500, 20_000))
        assertFalse(detector.onPoll(300, 20_001))   // 回退=变化 → 基线刷新
        assertFalse(detector.onPoll(300, 40_000))
        assertTrue(detector.onPoll(300, 40_001))
    }
}
