package com.novax.app.player

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 极简样式三条的位置开关（2026-12-24「极简进度条在底部」，界面测试上设备的第一批）。
 *
 * JVM 单测只能钉纯函数（让位量、菜单偏移量）。「栏真的落在屏幕哪一头」「菜单真的朝哪边弹」
 * 「换位以后 ✕ 和 ⋯ 还点得到」要在真实布局上量，所以这里用 Compose 界面测试在设备上量节点边界。
 * 挂载姿势对照主播放器：顶槽和底槽都在全屏 Box 里贴边放，⋯菜单是全屏覆盖层。
 *
 * 运行：adb shell am instrument -w -e class com.novax.app.player.MinimalBarsDeviceTest \
 *   com.novax.app.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class MinimalBarsDeviceTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = compose.activity

    /** 各回调被点了几次（断言在 runOnIdle 里读） */
    private class Hits {
        var back = 0
        var toggleMenu = 0
        var lock = 0
        var togglePlay = 0
    }

    private fun contract(h: Hits = Hits(), quickMenuOpen: Boolean = false) = NvControlContract(
        title = "sample",
        positionMs = 30_000L,
        durationMs = 120_000L,
        quickMenuOpen = quickMenuOpen,
        onBack = { h.back++ },
        onToggleQuickMenu = { h.toggleMenu++ },
        onLock = { h.lock++ },
        onTogglePlay = { h.togglePlay++ },
    )

    @Test
    fun seekBar_default_sitsAtTop() {
        setHostContent { MinimalSeekTopBar(contract(), Modifier.align(Alignment.TopCenter)) }

        val root = rootBounds()
        val close = bounds(R.string.player_cd_close)
        val more = bounds(R.string.player_sheet_more)
        assertTrue("关闭块应在屏幕上四分之一（centerY=${close.center.y}，root=${root}）", close.center.y < root.top + root.height / 4)
        assertTrue("更多块应在屏幕上四分之一（centerY=${more.center.y}）", more.center.y < root.top + root.height / 4)
        assertTrue("关闭块在左端（centerX=${close.center.x}）", close.center.x < root.left + root.width / 4)
        assertTrue("更多块在右端（centerX=${more.center.x}）", more.center.x > root.left + root.width * 3 / 4)
    }

    @Test
    fun seekBar_switchOn_sitsAtBottom_andBlocksStillClickable() {
        val hits = Hits()
        setHostContent {
            MinimalSeekTopBar(contract(hits), Modifier.align(Alignment.BottomCenter), atBottom = true)
        }

        val root = rootBounds()
        val close = bounds(R.string.player_cd_close)
        assertTrue(
            "开关打开后关闭块应在屏幕下四分之一（centerY=${close.center.y}，root=${root}）",
            close.center.y > root.top + root.height * 3 / 4,
        )
        assertTrue("关闭块仍在左端（centerX=${close.center.x}）", close.center.x < root.left + root.width / 4)

        // 换到下面以后 ✕ 与 ⋯ 仍要点得到（真点一次，回调各到一次）
        node(R.string.player_cd_close).performClick()
        node(R.string.player_sheet_more).performClick()
        compose.runOnIdle {
            assertEquals("✕ 应触发一次 onBack", 1, hits.back)
            assertEquals("⋯ 应触发一次菜单开关", 1, hits.toggleMenu)
        }
    }

    @Test
    fun buttonBar_default_sitsAtBottom() {
        val hits = Hits()
        setHostContent { MinimalBottomBar(contract(hits), Modifier.align(Alignment.BottomCenter)) }

        val root = rootBounds()
        val play = bounds(R.string.player_cd_play)
        assertTrue("播放钮应在屏幕下四分之一（centerY=${play.center.y}，root=${root}）", play.center.y > root.top + root.height * 3 / 4)
        node(R.string.player_cd_play).performClick()
        compose.runOnIdle { assertEquals("播放钮应触发一次 onTogglePlay", 1, hits.togglePlay) }
    }

    @Test
    fun buttonBar_switchOn_sitsAtTop_andStillClickable() {
        val hits = Hits()
        setHostContent {
            MinimalBottomBar(contract(hits), Modifier.align(Alignment.TopCenter), atTop = true)
        }

        val root = rootBounds()
        val play = bounds(R.string.player_cd_play)
        assertTrue(
            "开关打开后播放钮应在屏幕上四分之一（centerY=${play.center.y}，root=${root}）",
            play.center.y < root.top + root.height / 4,
        )
        node(R.string.player_cd_play).performClick()
        compose.runOnIdle { assertEquals("换到上面后播放钮仍应触发一次 onTogglePlay", 1, hits.togglePlay) }
    }

    @Test
    fun quickMenu_default_dropsDownRightBelowSeekBar() {
        val hits = Hits()
        val c = contract(hits, quickMenuOpen = true)
        setHostContent {
            MinimalSeekTopBar(c, Modifier.align(Alignment.TopCenter))
            MinimalQuickMenu(c, isRmvb = false)
        }

        val root = rootBounds()
        val close = bounds(R.string.player_cd_close)
        val lock = textBounds(R.string.player_cd_lock)
        val exit = textBounds(R.string.player_quick_exit)
        // 菜单顶边贴进度条下缘（量的是 ✕ 色块底边到「锁定」行顶边）
        assertEquals("菜单顶边应贴进度条下缘", px(gapBetweenBarAndMenu()), lock.top - close.bottom, px(TOLERANCE))
        // 退出是最后一行，整张菜单都在进度条下面
        assertTrue("默认下拉的菜单不应高过进度条（exit=$exit，close=$close）", exit.bottom > close.bottom)
        assertTrue("菜单应靠右（exit.right=${exit.right}，root=$root）", exit.right > root.left + root.width * 3 / 4)

        // 锁定行：点一次回调一次，且锁定行不自己关菜单
        text(R.string.player_cd_lock).performClick()
        compose.runOnIdle {
            assertEquals(1, hits.lock)
            assertEquals("锁定行不应自己关菜单", 0, hits.toggleMenu)
        }
    }

    @Test
    fun quickMenu_switchOn_popsUpRightAboveBottomSeekBar() {
        val hits = Hits()
        val c = contract(hits, quickMenuOpen = true)
        setHostContent {
            MinimalSeekTopBar(c, Modifier.align(Alignment.BottomCenter), atBottom = true)
            MinimalQuickMenu(c, isRmvb = false, anchorBottom = true)
        }

        val root = rootBounds()
        val close = bounds(R.string.player_cd_close)
        val lock = textBounds(R.string.player_cd_lock)
        val exit = textBounds(R.string.player_quick_exit)
        // 菜单底边贴进度条上缘（与默认态对称；量的是「退出播放器」行底边到 ✕ 色块顶边）
        assertEquals("菜单底边应贴底部进度条上缘", px(gapBetweenBarAndMenu()), close.top - exit.bottom, px(TOLERANCE))
        // 锁定是第一行，整张菜单都在进度条上面
        assertTrue("上弹的菜单不应低过进度条（lock=$lock，close=$close）", lock.bottom < close.top)
        assertTrue("菜单应靠右（exit.right=${exit.right}，root=$root）", exit.right > root.left + root.width * 3 / 4)

        // 退出行：点一次回调一次并关菜单
        text(R.string.player_quick_exit).performClick()
        compose.runOnIdle {
            assertEquals(1, hits.back)
            assertEquals("退出行点后应关菜单", 1, hits.toggleMenu)
        }
    }

    // ---- helpers ----

    private fun setHostContent(content: @Composable BoxScope.() -> Unit) {
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag(ROOT)) { content() }
        }
    }

    // 节点边界直接读像素（boundsInRoot），dp 阈值用当前屏幕密度换算，不依赖 ui-test 的取边界扩展

    private fun rootBounds(): Rect = compose.onNodeWithTag(ROOT).fetchSemanticsNode().boundsInRoot

    private fun bounds(resId: Int): Rect = node(resId).fetchSemanticsNode().boundsInRoot

    private fun textBounds(resId: Int): Rect = text(resId).fetchSemanticsNode().boundsInRoot

    private fun node(resId: Int) = compose.onNodeWithContentDescription(context.getString(resId))

    private fun text(resId: Int) = compose.onNodeWithText(context.getString(resId))

    private fun px(dp: Dp): Float = with(compose.density) { dp.toPx() }

    /**
     * 进度条两端的 ✕ 和 ⋯ 色块各是整块一个可点节点（36dp 见方，[MinimalSeekTopBarHeight]），
     * 所以从色块边缘到菜单第一行边缘，只剩菜单卡自己的 4dp 内边距。4 是被测组件里的常量，
     * 组件改了这个数要同步这里。
     */
    private fun gapBetweenBarAndMenu(): Dp = 4.dp

    private companion object {
        const val ROOT = "nv_test_root"

        /** 布局取整带来的误差上限 */
        val TOLERANCE = 2.dp
    }
}
