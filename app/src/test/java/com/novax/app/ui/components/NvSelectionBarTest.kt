package com.novax.app.ui.components

import android.app.Application
import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 多选底栏标签不被截断（2026-12-30）：底栏最多七个动作平分一行，360dp 宽的手机一格只有 51dp，
 * 英文标签（Add to favorites / Open with another app）单行放不下，原先被截成「Add to fav…」。
 * 中文标签四五个字，一直没暴露。改允许两行后，用真实文字度量把这条钉死。
 *
 * NATIVE 图形模式：文字宽度是真实度量（legacy 模式是近似值，换行不可信，见 NvUpdateDialogTest）。
 */
@RunWith(AndroidJUnit4::class)
@Config(
    sdk = [36],
    qualifiers = "en-rUS-w360dp-h800dp-xxhdpi",
    application = Application::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NvSelectionBarTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** 可写本地源的多选底栏：七个动作全出（FileBrowser 的 barActions 全集） */
    private val sevenLabels = listOf(
        R.string.files_play_selected,
        R.string.files_add_favorite,
        R.string.files_exclude_from_library,
        R.string.files_delete,
        R.string.files_move_to,
        R.string.files_open_with,
        R.string.files_deselect_all,
    ).map { context.getString(it) }

    @Test
    fun `英文七个动作在 360dp 宽手机上每个标签都完整显示`() {
        setBar(sevenLabels)
        sevenLabels.forEach { assertFullyShown(it) }
    }

    @Test
    fun `中文标签最多两行且不被截断`() {
        // Robolectric 的中文字体度量与真机不一致（行宽会和节点宽差几个像素），这里不量宽度，
        // 只看行数和有没有出省略号
        assertLabelsFit(listOf("播放所选", "添加到收藏", "排除出媒体库", "删除", "移动到…", "用其他应用打开", "取消全选"))
    }

    @Test
    fun `日文标签最多两行且不被截断`() {
        // 「ライブラリから除外」要三行，已改短成「除外」（与英文 Exclude 同口径）
        assertLabelsFit(listOf("選択を再生", "お気に入りに追加", "除外", "削除", "移動…", "別のアプリで開く", "すべて解除"))
    }

    private fun assertLabelsFit(labels: List<String>) {
        setBar(labels)
        labels.forEach { label ->
            val r = layout(label)
            assertTrue(
                "$label 最多两行且不出省略号：行数=${r.lineCount}",
                r.lineCount in 1..2 && (0 until r.lineCount).none { r.isLineEllipsized(it) },
            )
        }
    }

    private fun setBar(labels: List<String>) {
        compose.setContent {
            NvSelectionBar(labels.map { NvSelectionAction(it, Icons.Outlined.Close) {} })
        }
    }

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        assertTrue("没取到 $text 的文字布局", results.isNotEmpty())
        return results.first()
    }

    private fun assertFullyShown(text: String) {
        val r = layout(text)
        assertTrue(
            "$text 应完整显示（最多两行、不出省略号）：行数=${r.lineCount} 节点=${r.size.width}x${r.size.height}",
            r.lineCount in 1..2 && (0 until r.lineCount).none { r.isLineEllipsized(it) },
        )
    }

    @Test
    fun `放不下的标签才会出省略号`() {
        // 反例：证明上面两条断言的「不出省略号」不是空话
        val tooLong = "Supercalifragilisticexpialidocious"
        setBar(sevenLabels.drop(1) + tooLong)
        val r = layout(tooLong)
        assertTrue(r.lineCount >= 1 && (0 until r.lineCount).any { r.isLineEllipsized(it) })
    }
}
