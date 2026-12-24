package com.novax.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** 错误态重试的起始位置裁决（2026-12-24：中途出错从出错处继续，打开阶段出错回起始位置） */
class RetryResumeTest {

    @Test
    fun `从头打开_中途出错从出错位置继续`() {
        // 从头看到 40 分钟断网，重试不该回到开头
        assertEquals(2_400_000L, RetryResume.startPosition(enginePositionMs = 2_400_000L, startMs = 0L))
    }

    @Test
    fun `断点续播打开_中途出错从出错位置继续`() {
        assertEquals(1_260_000L, RetryResume.startPosition(enginePositionMs = 1_260_000L, startMs = 1_200_000L))
    }

    @Test
    fun `打开阶段出错_回到本次打开的起始位置`() {
        // 起播缓冲窗口内就失败：位置离起始点很近，按打开阶段出错处理（5 秒边界含等号）
        assertEquals(0L, RetryResume.startPosition(enginePositionMs = 3_000L, startMs = 0L))
        assertEquals(600_000L, RetryResume.startPosition(enginePositionMs = 600_000L, startMs = 600_000L))
        assertEquals(1_200_000L, RetryResume.startPosition(enginePositionMs = 1_205_000L, startMs = 1_200_000L))
    }

    @Test
    fun `拿不到引擎位置_回起始位置`() {
        assertEquals(0L, RetryResume.startPosition(enginePositionMs = null, startMs = 0L))
        assertEquals(900_000L, RetryResume.startPosition(enginePositionMs = null, startMs = 900_000L))
    }

    @Test
    fun `片尾出错_回起始位置`() {
        // 片尾数据坏：从出错处重试只会原地再报错
        assertEquals(0L, RetryResume.startPosition(enginePositionMs = 3_596_000L, startMs = 0L, durationMs = 3_600_000L))
    }

    @Test
    fun `时长未知_不启用片尾保护`() {
        assertEquals(3_596_000L, RetryResume.startPosition(enginePositionMs = 3_596_000L, startMs = 0L, durationMs = 0L))
    }
}
