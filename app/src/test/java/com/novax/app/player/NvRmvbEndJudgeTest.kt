package com.novax.app.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 兜底页 EndReached 的真播完裁决（2026-12-29） */
class NvRmvbEndJudgeTest {

    private val ended = NvRmvbEndJudge.STATE_ENDED
    private val stopped = NvRmvbEndJudge.STATE_STOPPED
    private val playing = NvRmvbEndJudge.STATE_PLAYING

    @Test
    fun `真播完_状态是已结束且播到了片尾`() {
        // 模拟器实测（10 秒片自然播完）：time/len 读成 0/0，最后一次位置 9634，时长 11145
        assertTrue(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 11145, 9634))
    }

    @Test
    fun `stop 之后的残留_播到片尾也不算`() {
        // 片尾卡住后点重试会先 stop()：此时位置已在片尾，只靠状态这道门挡住，不能当成播完切走
        assertFalse(NvRmvbEndJudge.isRealEnd(stopped, 0, 0, 1800006, 1800006 - 1_000))
        assertFalse(NvRmvbEndJudge.isRealEnd(stopped, 0, 0, 1800006, 1800006))
    }

    @Test
    fun `实测_卡住后点重试的残留`() {
        // 模拟器实测：stop() 后 90ms 补发一条，状态 5，位置 178031 / 时长 1800006
        assertFalse(NvRmvbEndJudge.isRealEnd(stopped, 0, 0, 1800006, 178031))
    }

    @Test
    fun `新片在播时来的残留_不算`() {
        assertFalse(NvRmvbEndJudge.isRealEnd(playing, 0, 0, 1800006, 1800006 - 1_000))
    }

    @Test
    fun `状态是已结束但没播到片尾_不算`() {
        // 上游断流提前 EOF：位置远小于时长
        assertFalse(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 1800006, 600000))
    }

    @Test
    fun `片尾容差_短片五秒`() {
        assertTrue(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 11145, 11145 - 5_000))
        assertFalse(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 11145, 11145 - 5_001))
    }

    @Test
    fun `片尾容差_长片按时长的百分之一`() {
        val tol = NvRmvbEndJudge.tailToleranceMs(1800006)
        assertTrue(tol > 5_000L)
        assertTrue(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 1800006, 1800006 - tol))
        assertFalse(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 1800006, 1800006 - tol - 1))
    }

    @Test
    fun `时长未知_判不了_不算`() {
        assertFalse(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 0, 5000))
    }

    @Test
    fun `不到五秒的短片_播过就算到片尾`() {
        assertTrue(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 3000, 2900))
    }

    @Test
    fun `实测_30分钟片自然播完`() {
        // 模拟器实测两次：最后一次位置 1799805 / 1799723，时长 1800006
        assertTrue(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 1800006, 1799723))
    }

    @Test
    fun `最远位置超过时长_也算播完`() {
        // 时长虚标（实际内容比声明的短）或跳转落点被夹到 length：越过时长就是到了片尾
        assertTrue(NvRmvbEndJudge.isRealEnd(ended, 0, 0, 11145, 12000))
    }

    @Test
    fun `旧口径_直接读到的位置挨着时长_仍然算`() {
        assertTrue(NvRmvbEndJudge.isRealEnd(stopped, 10000, 9800, 0, 0))
        assertTrue(NvRmvbEndJudge.isRealEnd(-1, 10000, 9800, 0, 0))
    }

    @Test
    fun `读不到状态_只认旧口径`() {
        assertFalse(NvRmvbEndJudge.isRealEnd(-1, 0, 0, 11145, 9634))
    }
}
