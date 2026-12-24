package com.novax.app.player

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真机/模拟器上的播放器行为锚（2026-12-24，界面测试上设备的第一批）：
 * 播到末尾后 ExoPlayer 的 play() 不会回到开头，seekTo(0)+play() 才重播——
 * 这是修复「播完按播放键没反应」（PlaybackFeatures.shouldReplayAtEnd /
 * togglePlayerOrReplay）所依据的事实，此前只在 media3 源码里核对过，这里在真实
 * 播放器上钉一遍。样片用 debug 构建的 assets/sample.mp4（只在 debug 变体，正式包不含）。
 *
 * 运行：adb shell am instrument -w -e class com.novax.app.player.EndedReplayDeviceTest \
 *   com.novax.app.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class EndedReplayDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var player: ExoPlayer

    @Test
    fun play_afterEnded_doesNothing_seekToZeroThenPlay_restarts() {
        instrumentation.runOnMainSync {
            // 优先软解：无头模拟器自带的 c2.goldfish.h264.decoder 在跳转后会卡死
            //（实测「previous call to queue exceeded timeout」→ 解码错误），软解没有这个问题；
            // 设备上没有软解器时排序不起作用，照常走硬解
            val renderers = DefaultRenderersFactory(context)
                .setMediaCodecSelector { mimeTypes, requiresSecure, requiresTunneling ->
                    MediaCodecUtil.getDecoderInfos(mimeTypes, requiresSecure, requiresTunneling)
                        .sortedByDescending { it.softwareOnly }
                }
            player = ExoPlayer.Builder(context, renderers).build()
            player.volume = 0f   // 无声跑：不让音频输出干扰判定
            // 默认数据源本身支持 asset:// 地址
            player.setMediaSource(
                ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
                    .createMediaSource(MediaItem.fromUri("asset:///sample.mp4")),
            )
            player.prepare()
            player.playWhenReady = true
        }
        try {
            // 等时长就绪（直播/无时长样片不在本用例范围）
            await("时长就绪") { player.duration > 0 }
            instrumentation.runOnMainSync {
                player.seekTo(player.duration - TAIL_MS)
                player.playWhenReady = true
            }
            await("播到末尾") { player.playbackState == Player.STATE_ENDED }

            // ① 播完态下 play()：不回头
            instrumentation.runOnMainSync { player.play() }
            SystemClock.sleep(1_000)
            var stateAfterPlay = Player.STATE_IDLE
            instrumentation.runOnMainSync { stateAfterPlay = player.playbackState }
            assertEquals("播完态 play() 不应重启播放", Player.STATE_ENDED, stateAfterPlay)

            // ② seekTo(0)+play()：从头重播
            instrumentation.runOnMainSync {
                player.seekTo(0)
                player.play()
            }
            await("重播出画") { player.isPlaying }
            var positionAfterReplay = Long.MAX_VALUE
            instrumentation.runOnMainSync { positionAfterReplay = player.currentPosition }
            assertTrue("重播应从头开始（position=$positionAfterReplay）", positionAfterReplay < REPLAY_HEAD_MS)
        } finally {
            instrumentation.runOnMainSync { player.release() }
        }
    }

    /**
     * 主线程上轮询直到条件成立。播放器一旦报错就立刻带着错误失败（不等超时），超时的失败信息里
     * 带当时的播放器状态（播放器调用必须在主线程）。
     */
    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val start = SystemClock.elapsedRealtime()
        var lastState = ""
        while (SystemClock.elapsedRealtime() - start < timeoutMs) {
            var ok = false
            var failure: Throwable? = null
            instrumentation.runOnMainSync {
                try {
                    player.playerError?.let {
                        failure = AssertionError("等待「$what」期间播放器出错（${stateLine()}）", it)
                    }
                    ok = cond()
                    lastState = stateLine()
                } catch (t: Throwable) {
                    failure = t
                }
            }
            failure?.let { throw it }
            if (ok) return
            SystemClock.sleep(100)
        }
        assertTrue("等待超时：$what（last $lastState）", false)
    }

    private fun stateLine(): String =
        "state=${player.playbackState} playWhenReady=${player.playWhenReady} playing=${player.isPlaying} " +
            "position=${player.currentPosition} duration=${player.duration}"

    private companion object {
        /** 离片尾多远开始等播完 */
        const val TAIL_MS = 500L

        /** 重播后位置的上限：证明回到了开头 */
        const val REPLAY_HEAD_MS = 3_000L
    }
}
