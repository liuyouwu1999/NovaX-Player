package com.novax.app.player

import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 接键盘的播放快捷键按键表（2026-12-24，参照 iPad 版） */
class NvKeyShortcutsTest {

    @Test
    fun `按键表_每个键各归其位`() {
        assertEquals(PlayerKeyAction.PLAY_PAUSE, NvKeyShortcuts.actionOf(Key.Spacebar))
        assertEquals(PlayerKeyAction.PLAY_PAUSE, NvKeyShortcuts.actionOf(Key.Enter))
        assertEquals(PlayerKeyAction.SEEK_BACK, NvKeyShortcuts.actionOf(Key.DirectionLeft))
        assertEquals(PlayerKeyAction.SEEK_FORWARD, NvKeyShortcuts.actionOf(Key.DirectionRight))
        assertEquals(PlayerKeyAction.SPEED_DOWN, NvKeyShortcuts.actionOf(Key.LeftBracket))
        assertEquals(PlayerKeyAction.SPEED_UP, NvKeyShortcuts.actionOf(Key.RightBracket))
        assertEquals(PlayerKeyAction.SPEED_RESET, NvKeyShortcuts.actionOf(Key.Backslash))
        assertEquals(PlayerKeyAction.CYCLE_ASPECT, NvKeyShortcuts.actionOf(Key.F))
        assertEquals(PlayerKeyAction.ESCAPE, NvKeyShortcuts.actionOf(Key.Escape))
    }

    @Test
    fun `不在表里的键不拦`() {
        assertNull(NvKeyShortcuts.actionOf(Key.A))
        assertNull(NvKeyShortcuts.actionOf(Key.DirectionUp))
        assertNull(NvKeyShortcuts.actionOf(Key.DirectionCenter))
        assertNull(NvKeyShortcuts.actionOf(Key.Back))
        assertNull(NvKeyShortcuts.actionOf(Key.VolumeUp))
        assertNull(NvKeyShortcuts.actionOf(Key.MediaPlayPause))
    }

    @Test
    fun `带 Ctrl 或 Meta 或 Alt 的组合键不拦`() {
        assertNull(NvKeyShortcuts.actionOf(Key.Spacebar, ctrl = true))
        assertNull(NvKeyShortcuts.actionOf(Key.F, meta = true))
        assertNull(NvKeyShortcuts.actionOf(Key.DirectionLeft, alt = true))
    }

    @Test
    fun `播放暂停与 Esc 不吃长按重复_其余允许`() {
        assertFalse(NvKeyShortcuts.acceptsRepeat(PlayerKeyAction.PLAY_PAUSE))
        assertFalse(NvKeyShortcuts.acceptsRepeat(PlayerKeyAction.ESCAPE))
        assertTrue(NvKeyShortcuts.acceptsRepeat(PlayerKeyAction.SEEK_BACK))
        assertTrue(NvKeyShortcuts.acceptsRepeat(PlayerKeyAction.SPEED_UP))
    }

    @Test
    fun `全锁态只放行 Esc`() {
        for (action in PlayerKeyAction.entries) {
            val allowed = NvKeyShortcuts.allowedWhenLocked(action)
            if (action == PlayerKeyAction.ESCAPE) assertTrue("Esc 锁定时应仍可退出", allowed)
            else assertFalse("锁定时应吞掉 $action", allowed)
        }
    }
}
