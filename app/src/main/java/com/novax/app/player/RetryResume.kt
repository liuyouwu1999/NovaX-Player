package com.novax.app.player

/**
 * 错误态重试的起始位置裁决（纯函数，2026-12-24，参照 iPad 版规则）：
 * 播放中途出错的从出错位置继续；只有打开阶段就出错的，才回到这一次打开本来要从哪里开始。
 *
 * 此前 PlayerActivity.restartPlayback 固定用启动参数重新起播，起始位置是本次打开时的
 * 位置——从头看到 40 分钟时断网，点重试会回到开头。
 */
object RetryResume {

    /** 出错位置至少越过起始位置这么多，才算「播放中途出错」；更小的差距按打开阶段出错处理 */
    const val MIN_DELTA_MS = 5_000L

    /** 片尾保护窗：出错位置已在最后这么多毫秒内，视为片尾出错 */
    const val TAIL_WINDOW_MS = 5_000L

    /**
     * @param enginePositionMs 出错时引擎的位置；拿不到（无引擎/不是同一个目标）传 null
     * @param startMs 本次打开本来要从哪里开始
     * @param durationMs 媒体时长，未知传 0
     */
    fun startPosition(enginePositionMs: Long?, startMs: Long, durationMs: Long = 0L): Long {
        val at = enginePositionMs ?: return startMs
        if (at <= startMs + MIN_DELTA_MS) return startMs
        // 片尾出错（数据损坏/索引坏在最后几秒）：从出错处重试只会原地再报错，维持旧行为回起始位置
        if (durationMs > 0L && at >= durationMs - TAIL_WINDOW_MS) return startMs
        return at
    }
}
