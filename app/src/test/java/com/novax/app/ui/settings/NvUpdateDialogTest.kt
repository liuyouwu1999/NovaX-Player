package com.novax.app.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.R
import com.novax.app.data.update.NvChangelogExtractor
import com.novax.app.data.update.NvRelease
import com.novax.app.data.update.NvReleaseAsset
import com.novax.app.data.update.UpdateCheckResult
import com.novax.app.ui.theme.NovaXTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 更新弹窗界面级回归（2026-12-08，设计 docs/superpowers/specs/2026-12-08-update-dialog-scroll-short-notes-design.md §5）。
 *
 * 起因：v1.0.0.26 发布说明 12 条在 360dp 宽手机上折成 21 行，把「立即下载安装」等按钮顶出弹窗可见范围——
 * text 槽不能滚动，超高部分被 Surface 裁掉。本测试用真实渲染把这条红线钉死：**任何屏幕高度、任何系统字号下，
 * 动作按钮必须完整落在弹窗范围内且点击有反应**。
 *
 * 环境口径（探针实测，勿凭直觉改）：
 * - NATIVE 图形模式：文字度量真实（14sp 汉字宽 14dp）；legacy 模式文字宽度是近似值，换行不可信。
 * - 屏幕宽度取 312dp 而非 360dp：此环境下弹窗面板与窗口同宽、内容左右各缩 24dp，正文宽 = 312 − 48 = 264dp，
 *   与真机 360dp 宽手机（面板 312dp）逐像素同口径；高度 720dp 相当于 800dp 屏去掉系统栏后的窗口。
 * - 系统字号：改 Resources 的 Configuration.fontScale。在内容里覆盖 LocalDensity 无效——Dialog 另起
 *   组合，其 Density 取自视图上下文的资源配置。
 * - 弹窗可见范围 = 标题往上最近的 IsContainer 祖先（M3 Surface）；超高内容正是被它裁掉。
 *
 * 断言不用 assertIsDisplayed() 判按钮可见：它不检测祖先裁剪，节点被裁掉时照样通过。这里量实际边界
 * （[assertInsideDialog]）并真点一下（[performClick] 后回调计数），被裁掉的按钮点不到。
 */
@RunWith(AndroidJUnit4::class)
@Config(
    sdk = [36],
    qualifiers = "zh-rCN-w312dp-h720dp-xxhdpi",
    // 不启动真实 Application（NvApp）：它会在启动时和每个 Activity 停止时（前台计数归零=退后台）
    // 异步跑隐私重锁、读写 DataStore。本测试只渲染一个弹窗，用不上这些；而「DataStore 有写入在途时
    // Robolectric 拆除环境 → 此后该进程写入不返回」正是 UpdateViewModelStateMachineTest 那一族
    // 楔死的已知形态（全量 1657 例首跑时它整类楔死过一次）。换成裸 Application，本类零后台副作用。
    application = Application::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NvUpdateDialogTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val titleText get() = context.getString(R.string.update_dialog_new_version, TAG)
    private val installText get() = context.getString(R.string.update_btn_install)
    private val browserText get() = context.getString(R.string.update_btn_browser)
    private val ignoreText get() = context.getString(R.string.update_btn_ignore_version)
    private val laterText get() = context.getString(R.string.update_btn_later)
    private val truncatedText get() = context.getString(R.string.update_changelog_truncated)

    private var installClicks = 0
    private var browserClicks = 0
    private var ignoreClicks = 0
    private var laterClicks = 0

    @Test fun `长说明_大字号竖屏_主按钮与次按钮完整可见且可点`() {
        // 每条约 44 个汉字宽：1.3 倍字号下正文每行 14.5 字，折 3 行，5 条共 15 行——远超高说明区
        showDialog(longLines(5), fontScale = 1.3f)

        assertInsideDialog(installText)
        compose.onNodeWithText(installText).performClick()
        assertEquals(1, installClicks)

        assertInsideDialog(ignoreText)
        compose.onNodeWithText(ignoreText).performClick()
        assertEquals(1, ignoreClicks)
        assertInsideDialog(laterText)
    }

    @Test fun `长说明_最大字号竖屏_主按钮完整可见且可点`() {
        showDialog(longLines(5), fontScale = 1.5f)

        assertInsideDialog(installText)
        compose.onNodeWithText(installText).performClick()
        assertEquals(1, installClicks)
        assertInsideDialog(laterText)
        compose.onNodeWithText(laterText).performClick()
        assertEquals(1, laterClicks)
    }

    @Test fun `长说明_说明区可滚动_滚动后按钮位置不变`() {
        showDialog(longLines(5), fontScale = 1.3f)
        val before = compose.onNodeWithText(installText).fetchSemanticsNode().boundsInWindow

        // 末条起初不在说明区可视范围内，滚动说明区后可见
        val last = compose.onNodeWithText("5. $LONG", substring = true)
        last.performScrollTo()
        last.assertIsDisplayed()

        // 说明区滚动不得牵动动作区
        assertEquals(before, compose.onNodeWithText(installText).fetchSemanticsNode().boundsInWindow)
    }

    @Test fun `短说明_标准字号_全部条目与按钮可见且可点`() {
        // v1.0.0.26 改短后的真实形态：4 条、每条一行——说明区不该出现内滚动，布局与改造前一致
        val lines = listOf(
            "新增 NAS 文件管理：改名、删除、移动",
            "新增独立收藏页，首页和文件页都能进",
            "文件改名或移动后，收藏和记录跟着走",
            "覆盖安装升级，数据全部保留",
        )
        showDialog(lines)

        lines.forEachIndexed { i, line ->
            compose.onNodeWithText("${i + 1}. $line").assertIsDisplayed()
        }
        compose.onNodeWithText(truncatedText).assertDoesNotExist()
        assertInsideDialog(installText)
        compose.onNodeWithText(installText).performClick()
        assertEquals(1, installClicks)
        assertInsideDialog(ignoreText)
        assertInsideDialog(laterText)
    }

    @Test
    @Config(sdk = [36], qualifiers = "zh-rCN-w656dp-h312dp-xxhdpi")
    fun `横屏矮窗口_滚动到底后按钮完整可见且可点`() {
        // 可用高度不足以「说明区滚动 + 动作区固定」：退化为整列滚动，按钮必须滑得到
        showDialog(longLines(5))

        val surface = dialogSurfaceBounds()
        compose.onNodeWithText(installText).performScrollTo()
        assertInsideDialog(installText, surface)
        compose.onNodeWithText(installText).performClick()
        assertEquals(1, installClicks)

        compose.onNodeWithText(laterText).performScrollTo()
        assertInsideDialog(laterText, surface)
        compose.onNodeWithText(laterText).performClick()
        assertEquals(1, laterClicks)
    }

    @Test
    @Config(sdk = [36], qualifiers = "zh-rCN-w656dp-h312dp-xxhdpi")
    fun `横屏矮窗口_短说明_按钮完整可见且可点`() {
        showDialog(shortLines())

        compose.onNodeWithText(installText).performScrollTo()
        assertInsideDialog(installText)
        compose.onNodeWithText(installText).performClick()
        assertEquals(1, installClicks)
    }

    @Test fun `说明超过5条_只显示前5条并提示已折叠`() {
        showDialog(longLines(8))

        (1..5).forEach { compose.onNodeWithText("$it. $LONG", substring = true).assertExists() }
        (6..8).forEach { compose.onNodeWithText("$it. $LONG", substring = true).assertDoesNotExist() }
        compose.onNodeWithText(truncatedText).assertExists()
    }

    @Test fun `说明恰好5条_不提示已折叠`() {
        showDialog(longLines(5))

        compose.onNodeWithText(truncatedText).assertDoesNotExist()
    }

    @Test fun `无法校验安装包_主按钮为浏览器下载且可点`() {
        showDialog(longLines(5), canInstall = false, fontScale = 1.3f)

        compose.onNodeWithText(installText).assertDoesNotExist()
        assertInsideDialog(browserText)
        compose.onNodeWithText(browserText).performClick()
        assertEquals(1, browserClicks)
        assertInsideDialog(ignoreText)
        assertInsideDialog(laterText)
    }

    @Test fun `大字号_次按钮标签单行完整显示`() {
        // 旧实现两枚次按钮固定各半宽：1.3 倍字号时「忽略此版本」折行后被裁成「忽略此版」
        showDialog(shortLines(), fontScale = 1.5f)

        assertSingleLine(ignoreText)
        assertSingleLine(laterText)
        assertInsideDialog(ignoreText)
        assertInsideDialog(laterText)
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w312dp-h720dp-xxhdpi")
    fun `英文_默认字号_次按钮标签单行完整显示`() {
        // 英文标签比中文宽，默认字号下并排就放不下（旧实现「Ignore version」折成两行只剩「Ignore」）
        showDialog(shortLines())

        assertSingleLine(context.getString(R.string.update_btn_ignore_version))
        assertSingleLine(context.getString(R.string.update_btn_later))
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w656dp-h312dp-xxhdpi")
    fun `英文_横屏矮窗口_按钮完整可见且可点`() {
        val install = context.getString(R.string.update_btn_install)
        showDialog(shortLines())

        compose.onNodeWithText(install).performScrollTo()
        assertInsideDialog(install)
        compose.onNodeWithText(install).performClick()
        assertEquals(1, installClicks)
    }

    // ---------- 辅助 ----------

    @Suppress("DEPRECATION")
    private fun showDialog(
        lines: List<String>,
        canInstall: Boolean = true,
        fontScale: Float = 1f,
    ) {
        // 字号缩放只影响 sp（文字随系统字号变大），dp 不变——与系统字号的行为一致。须在弹窗创建前设置
        context.resources.configuration.fontScale = fontScale
        val body = lines.joinToString("\n") { "- $it" }
        val release = NvRelease(
            tagName = TAG,
            htmlUrl = "https://example.invalid/$TAG",
            body = body,
            assets = emptyList(),
        )
        val check = UpdateCheckResult.Available(
            release = release,
            changelog = NvChangelogExtractor.extract(body),
            asset = if (canInstall) NvReleaseAsset("a.apk", "u") else null,
            sums = if (canInstall) emptyMap() else null,
        )
        compose.setContent {
            NovaXTheme {
                NvUpdateAvailableDialog(
                    check = check,
                    currentVersion = "1.0.0.26",
                    onInstall = { installClicks++ },
                    onBrowser = { browserClicks++ },
                    onCopyLink = {},
                    onViewNotes = {},
                    onIgnore = { ignoreClicks++ },
                    onLater = { laterClicks++ },
                )
            }
        }
    }

    /**
     * 标签必须单行且横向排得下：折行后第二行会被 48dp 高的按钮藏掉，用户看到的是被裁短的文案。
     * 不用 didOverflowWidth 判定——亚像素舍入让它在正常状态下也为 true；也不查高度——大字号下
     * 行框比按钮内容区高 1~2dp 是按钮自身的固有限制，主按钮同样如此，字是完整的。
     */
    private fun assertSingleLine(text: String) {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val r = results.single()
        val lineRight = if (r.lineCount > 0) r.getLineRight(r.lineCount - 1) else 0f
        assertTrue(
            "$text 应单行完整显示：行数=${r.lineCount} 末行右缘=$lineRight 节点宽=${r.size.width}",
            r.lineCount == 1 && lineRight <= r.size.width + 1f,
        )
    }

    /**
     * 弹窗可见范围 = M3 Surface 的边界：从标题往上最近的带 IsContainer 语义的祖先。
     * IsContainer 虽已弃用，M3 1.4.0 的 Surface 仍只设这一个键（新键 IsTraversalGroup 不在链上）。
     */
    @Suppress("DEPRECATION")
    private fun dialogSurfaceBounds(): Rect {
        val title = compose.onNodeWithText(titleText).fetchSemanticsNode()
        val surface = generateSequence(title) { it.parent }
            .first { it.config.contains(SemanticsProperties.IsContainer) }
        return surface.boundsInWindow
    }

    private fun assertInsideDialog(text: String, surface: Rect = dialogSurfaceBounds()) {
        val node = compose.onNodeWithText(text).fetchSemanticsNode()
        val b = node.boundsInWindow
        assertTrue(
            "$text 应有非零可见范围（空矩形=整个落在窗口之外）：节点=$b 弹窗=$surface",
            b.width > 1f && b.height > 1f,
        )
        assertTrue(
            "$text 应完整落在弹窗内：节点=$b 弹窗=$surface",
            b.top >= surface.top - 1f && b.bottom <= surface.bottom + 1f &&
                b.left >= surface.left - 1f && b.right <= surface.right + 1f,
        )
    }

    private companion object {
        const val TAG = "v1.0.0.27"
        const val LONG = "这是一条为测试而写的很长很长的更新说明用来保证每一条都会在弹窗里折成好几行"

        fun longLines(n: Int): List<String> = (1..n).map { "$LONG（第 $it 条）" }
        fun shortLines(): List<String> = listOf(
            "新增 NAS 文件管理：改名、删除、移动",
            "新增独立收藏页，首页和文件页都能进",
        )
    }
}
