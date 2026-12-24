package com.novax.app.player

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 实体音量键步进（2026-12-24：拦键自调 STREAM_MUSIC + 自家音量条） */
class NvVolumeKeysTest {

    @Test
    fun `只认音量上下两个键`() {
        assertTrue(NvVolumeKeys.isVolumeKey(KeyEvent.KEYCODE_VOLUME_UP))
        assertTrue(NvVolumeKeys.isVolumeKey(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertFalse(NvVolumeKeys.isVolumeKey(KeyEvent.KEYCODE_VOLUME_MUTE))
        assertFalse(NvVolumeKeys.isVolumeKey(KeyEvent.KEYCODE_DPAD_UP))
        assertFalse(NvVolumeKeys.isVolumeKey(KeyEvent.KEYCODE_SPACE))
    }

    @Test
    fun `按一次走一格`() {
        assertEquals(6, NvVolumeKeys.step(current = 5, keyCode = KeyEvent.KEYCODE_VOLUME_UP, maxVolume = 15))
        assertEquals(4, NvVolumeKeys.step(current = 5, keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, maxVolume = 15))
    }

    @Test
    fun `到头到尾夹住不越界`() {
        assertEquals(15, NvVolumeKeys.step(current = 15, keyCode = KeyEvent.KEYCODE_VOLUME_UP, maxVolume = 15))
        assertEquals(0, NvVolumeKeys.step(current = 0, keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, maxVolume = 15))
    }

    @Test
    fun `非音量键或最大音量异常时原样返回`() {
        assertEquals(7, NvVolumeKeys.step(current = 7, keyCode = KeyEvent.KEYCODE_DPAD_UP, maxVolume = 15))
        assertEquals(7, NvVolumeKeys.step(current = 7, keyCode = KeyEvent.KEYCODE_VOLUME_UP, maxVolume = 0))
    }
}
