package com.novax.app.player

import androidx.compose.ui.input.key.Key

/**
 * 接键盘的播放快捷键（2026-12-24，参照 iPad 版的按键表；纯函数 JVM 可测）：
 * 空格/回车 = 播放暂停；左右方向键 = 按设置里的「快进快退秒数」后退/前进；
 * [ ] = 倍速减/加 0.1；\ = 回到 1x；F = 依次切换画面比例；Esc = 先关面板，没有面板时退出播放器。
 *
 * Ctrl/Meta/Alt 组合键一律不拦（留给系统与输入法）；媒体键（耳机线控/蓝牙）不经这里——
 * 由 MediaSession 处理；音量键由两个宿主 Activity 另行拦下（见 NvVolumeKeys）。
 * 动作只描述「要做什么」，两个播放页各自接到自己的回调。
 */
enum class PlayerKeyAction {
    PLAY_PAUSE, SEEK_BACK, SEEK_FORWARD, SPEED_DOWN, SPEED_UP, SPEED_RESET, CYCLE_ASPECT, ESCAPE,
}

object NvKeyShortcuts {

    fun actionOf(key: Key, ctrl: Boolean = false, meta: Boolean = false, alt: Boolean = false): PlayerKeyAction? {
        if (ctrl || meta || alt) return null
        return when (key) {
            Key.Spacebar, Key.Enter, Key.NumPadEnter -> PlayerKeyAction.PLAY_PAUSE
            Key.DirectionLeft -> PlayerKeyAction.SEEK_BACK
            Key.DirectionRight -> PlayerKeyAction.SEEK_FORWARD
            Key.LeftBracket -> PlayerKeyAction.SPEED_DOWN
            Key.RightBracket -> PlayerKeyAction.SPEED_UP
            Key.Backslash -> PlayerKeyAction.SPEED_RESET
            Key.F -> PlayerKeyAction.CYCLE_ASPECT
            Key.Escape -> PlayerKeyAction.ESCAPE
            else -> null
        }
    }

    /** 播放暂停与 Esc 不吃长按重复（按住不放只算一次）；快进快退与倍速允许重复（按住连续生效） */
    fun acceptsRepeat(action: PlayerKeyAction): Boolean = when (action) {
        PlayerKeyAction.PLAY_PAUSE, PlayerKeyAction.ESCAPE -> false
        else -> true
    }

    /**
     * 全锁态下哪些键还放行：只有 Esc（它等于硬件返回键，锁定时本来就能退出播放器）。
     * 锁定是为了防误触，键盘的播放/快进/倍速/比例键在锁态下一律吞掉，不执行。
     */
    fun allowedWhenLocked(action: PlayerKeyAction): Boolean = action == PlayerKeyAction.ESCAPE
}
