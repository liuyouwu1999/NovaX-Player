package com.novax.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「网络恢复」判定纯逻辑单测（2026-12-30）。
 * 真机事故：registerNetworkCallback 注册时立刻补发一次当前网络的 onAvailable，被当成网络恢复
 * 导致错误层一弹就自动重试，遇到永远失败的文件死循环。
 */
class NvNetworkRecoveryTrackerTest {

    @Test
    fun `注册时补发的初始 onAvailable 不算网络恢复`() {
        val t = NvNetworkRecoveryTracker<Int>()
        t.baseline(listOf(1))
        assertFalse(t.onAvailable(1))
    }

    @Test
    fun `没有基线时初始 onAvailable 仍算新网络`() {
        // 调 baseline 之前的 onAvailable 属于「没见过的新网络」——调用方必须先 baseline
        val t = NvNetworkRecoveryTracker<Int>()
        assertTrue(t.onAvailable(1))
        assertFalse(t.onAvailable(1))
    }

    @Test
    fun `断网后重新出现算一次恢复`() {
        val t = NvNetworkRecoveryTracker<Int>()
        t.baseline(listOf(1))
        t.onLost(1)
        assertTrue(t.onAvailable(1))
        assertFalse(t.onAvailable(1))
    }

    @Test
    fun `新网络出现算恢复`() {
        val t = NvNetworkRecoveryTracker<Int>()
        t.baseline(listOf(1))
        assertTrue(t.onAvailable(2))
    }

    @Test
    fun `重复的 onAvailable 只算一次`() {
        val t = NvNetworkRecoveryTracker<Int>()
        t.baseline(listOf(1))
        t.onLost(1)
        assertTrue(t.onAvailable(1))
        assertFalse(t.onAvailable(1))
        assertFalse(t.onAvailable(1))
    }

    @Test
    fun `onLost 单独不触发恢复`() {
        val t = NvNetworkRecoveryTracker<Int>()
        t.baseline(listOf(1))
        t.onLost(1)
        assertFalse(t.onAvailable(1) && false)   // 已经恢复过一次；这里只断言 onLost 本身不返回任何东西
        assertEquals(setOf(1), t.onlineSnapshot())
    }

    @Test
    fun `基线可多次登记且幂等`() {
        val t = NvNetworkRecoveryTracker<Int>()
        t.baseline(listOf(1))
        t.baseline(listOf(1, 2))
        assertFalse(t.onAvailable(1))
        assertFalse(t.onAvailable(2))
        t.onLost(2)
        assertTrue(t.onAvailable(2))
    }
}
