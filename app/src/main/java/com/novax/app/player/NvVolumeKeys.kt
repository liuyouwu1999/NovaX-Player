package com.novax.app.player

import android.view.KeyEvent

/**
 * 实体音量键 → 应用自己的音量条（2026-12-24，参照 iPad 版）。此前按音量键出的是系统音量
 * 面板，右缘滑动出的是应用竖条，两种调法两个样子；两个播放页的 Activity 现在拦下音量键
 * 自己调 STREAM_MUSIC（flag=0 不带系统界面），再让界面刷自家竖条。纯函数 JVM 可测。
 * 锁屏与其他应用不受影响——按键只到前台播放页。
 */
object NvVolumeKeys {

    /** 自家音量条显示时长（连按顺延） */
    const val INDICATOR_MS = 2_000L

    fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    /** 按一次走一格（与系统音量键步进一致），夹在 0..maxVolume；非音量键或 maxVolume<=0 原样返回 */
    fun step(current: Int, keyCode: Int, maxVolume: Int): Int {
        if (!isVolumeKey(keyCode) || maxVolume <= 0) return current
        val delta = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
        return (current + delta).coerceIn(0, maxVolume)
    }
}
