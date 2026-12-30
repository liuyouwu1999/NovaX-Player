package com.novax.app.player

/**
 * 兜底页 EndReached 的真播完裁决（纯函数，2026-12-29）。
 *
 * 背景：2026-09-21 加的近尾门只认「直接读到的 time≈length」，其余（len<=0）一律当 stop() 残留丢掉。
 * 2026-12-29 在模拟器和真机上实测，真播完时这两项读出来也是 0/0（事件经 UI 线程转一手，VLC 已把
 * 时间清零），于是真播完被一并丢掉：兜底页播完不自动连播，画面停在最后一帧。
 *
 * 实测到的事件形态（libvlc-all 4.0.0-eap29，[NvRmvbEndJudgeTest] 里有对应数字）：
 * - 真播完：播放器状态 = Ended，time/len = 0/0，最后一次 TimeChanged 比时长早零点几秒到
 *   1.5 秒（10 秒片约 1.4 秒，30 分钟片约 0.3 秒）；
 * - stop() 后约 90ms 补发的残留：状态 = Stopped，读出来同样是 0/0。片尾卡住后点重试也走
 *   stop()，那时本片的最远位置就在片尾，只靠状态区分；
 * - 播放中直接换下一个文件不调用 stop()，没有残留事件。
 *
 * 所以裁决是：状态是 Ended，且本片播到过片尾（按 TimeChanged 记下的最远位置，用户跳转的
 * 落点也算）。上游断流造成的提前 EOF 实测同样是 Ended、0/0（2026-12-30 真机和模拟器：
 * 拉流卡住后上游断开），卡在哪，页面记下的最远位置就停在哪——多数远小于时长，进不来；
 * 但卡在片尾容差里时单靠这个函数分不开，兜底页在错误层弹出、重试或切集进行中一律
 * 不理 EndReached。
 */
internal object NvRmvbEndJudge {

    /** libvlc_state_t（eap29 实测）：Playing=3、Stopped=5、Ended=6 */
    const val STATE_PLAYING = 3
    const val STATE_STOPPED = 5
    const val STATE_ENDED = 6

    /** 旧口径的容差：直接读到的位置离时长这么近就算播完 */
    const val DIRECT_TAIL_MS = 1_500L

    /** 按最远位置判片尾的容差下限（实测 10 秒片最后一个时间戳比时长早 1.4 秒左右） */
    const val MIN_TAIL_MS = 5_000L

    /**
     * 按最远位置判片尾的容差：按时长的 1% 放宽。RMVB/AVI 声明的时长本身有误差，片越长差得越多，
     * 固定 5 秒对长片偏紧。代价是断流断在最后这 1% 里时，会和真播完一样切下一个文件；
     * 不到 10 分钟的片子固定 5 秒，越短的片子这个占比越大（几秒长的测试片能占到一半）。
     */
    fun tailToleranceMs(durationMs: Long): Long = maxOf(MIN_TAIL_MS, durationMs / 100)

    fun isRealEnd(
        state: Int,
        directLenMs: Long,
        directTimeMs: Long,
        durationMs: Long,
        maxTimeSeenMs: Long,
    ): Boolean {
        // 旧口径保留：有的设备上事件到得早，还能读到真实位置
        val directEnd = directLenMs > 0L && directTimeMs >= directLenMs - DIRECT_TAIL_MS
        if (directEnd) return true
        val playedToTail = durationMs > 0L && maxTimeSeenMs >= durationMs - tailToleranceMs(durationMs)
        return state == STATE_ENDED && playedToTail
    }

    /**
     * 没到片尾就结束：状态是 Ended、时长已知、播过东西，却不算真播完——网络流中途断开，
     * 或者文件本身不完整。时长未知的流分不清是播完还是断流，不判。
     */
    fun isEndedEarly(state: Int, durationMs: Long, maxTimeSeenMs: Long, nearEnd: Boolean): Boolean =
        !nearEnd && state == STATE_ENDED && durationMs > 0L && maxTimeSeenMs > 0L

    /** 本页自己调过 stop() 之后多久内的 EndReached 算残留（实测 +90ms 到，留足主线程排队的余量） */
    const val OWN_STOP_RESIDUE_MS = 1_500L

    /**
     * 这条 EndReached 算不算「已结束」（2026-12-30）。状态是 Ended 当然算。是 Stopped 时分两种：
     * 本页刚调过 stop()（[sinceOwnStopMs] 不超过 [residueWindowMs]）就是 stop() 的残留，不算；
     * 没调过 stop() 却读到 Stopped，是事件处理晚了一步、状态已经翻过去的真播完，算。
     * 后一种在模拟器上实测到（重试之后那次播完），只认 Ended 会把它当残留丢掉。
     */
    fun isEndedReading(
        state: Int,
        sinceOwnStopMs: Long,
        residueWindowMs: Long = OWN_STOP_RESIDUE_MS,
    ): Boolean = state == STATE_ENDED || (state == STATE_STOPPED && sinceOwnStopMs > residueWindowMs)
}
