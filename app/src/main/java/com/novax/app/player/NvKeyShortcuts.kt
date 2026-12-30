package com.novax.app.player

import androidx.compose.ui.input.key.Key

/**
 * 接键盘的播放快捷键（2026-12-24，参照平板端的按键表；纯函数 JVM 可测）：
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

    /**
     * 加载窗口里按的键要不要先记下、等播放页出来再补做（2026-12-30）：只记快进/快退/播放
     * 暂停。倍速和画面比例要等面板状态，Esc 等于返回键（系统本来就会处理），都不记。
     */
    fun isLoadBufferable(action: PlayerKeyAction): Boolean = when (action) {
        PlayerKeyAction.SEEK_BACK, PlayerKeyAction.SEEK_FORWARD, PlayerKeyAction.PLAY_PAUSE -> true
        else -> false
    }

    /**
     * 播放页还没画出来时，宿主 Activity 在 onKeyDown 里先接住的键（那里拿到的是 Android 键码，
     * 不是 Compose 的 Key）。只认左右方向键和空格/回车，其余返回 null。
     */
    fun actionOfKeyCode(keyCode: Int): PlayerKeyAction? = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> PlayerKeyAction.SEEK_BACK
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> PlayerKeyAction.SEEK_FORWARD
        android.view.KeyEvent.KEYCODE_SPACE,
        android.view.KeyEvent.KEYCODE_ENTER,
        android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
        -> PlayerKeyAction.PLAY_PAUSE
        else -> null
    }
}
