package com.novax.app.player

import androidx.compose.ui.input.key.Key
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 接键盘的播放快捷键按键表（2026-12-24，参照平板端） */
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

    @Test
    fun `加载窗口只记快进快退和播放暂停`() {
        // 播放页还没出来时按的键，先记下等播放器就绪再补做；其余的不记
        assertTrue(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.SEEK_FORWARD))
        assertTrue(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.SEEK_BACK))
        assertTrue(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.PLAY_PAUSE))
        assertFalse(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.SPEED_UP))
        assertFalse(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.SPEED_RESET))
        assertFalse(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.CYCLE_ASPECT))
        assertFalse(NvKeyShortcuts.isLoadBufferable(PlayerKeyAction.ESCAPE))
    }

    @Test
    fun `页面没画出来时 Activity 层先接住的键`() {
        // 那里拿到的是 Android 键码；只认左右方向键和空格/回车
        assertEquals(PlayerKeyAction.SEEK_BACK, NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(PlayerKeyAction.SEEK_FORWARD, NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(PlayerKeyAction.PLAY_PAUSE, NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_SPACE))
        assertEquals(PlayerKeyAction.PLAY_PAUSE, NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_ENTER))
        assertEquals(PlayerKeyAction.PLAY_PAUSE, NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertNull(NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_BACK))
        assertNull(NvKeyShortcuts.actionOfKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }
}
