package com.novax.app.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.novax.app.R
import com.novax.app.data.update.NvChangelogExtractor
import com.novax.app.data.update.UpdateCheckResult
import com.novax.app.ui.components.NvPrimaryButton
import com.novax.app.ui.components.NvSecondaryButton
import com.novax.app.ui.components.NvShape
import com.novax.app.ui.components.NvSpacing
import com.novax.app.ui.components.NvTypography
import com.novax.app.ui.components.nvVerticalScrollbar
import com.novax.app.ui.theme.NvColors

/**
 * 更新弹窗组（spec §2.4「发现新版弹窗」：手动/自动共用一组件；宿主 = MainActivity 的 DialogHost）。
 * 视觉沿用 NvConfirmDialog 既有约定（GlassFillStrong 容器 + NvShape.Dialog 圆角）。
 *
 * 2026-10-26 用户反馈返工（四项）：
 * - changelog 逐行 1、2、3 编号（此前无分点难读）；
 * - 按钮全部可辨识——主动作 NvPrimaryButton 填充、次动作 NvSecondaryButton 描边胶囊、
 *   链接类下划线小字（此前正文里三个无边框 TextButton 看不出可点）；
 * - 新增「忽略此版本」（方案 1）：记录 tag 后自动检查对同版本静默，新版本出现恢复提醒；
 * - 文字清理见 NvChangelogExtractor（去 H1/H2/加粗星号，弹窗不再透出 Markdown 残迹）。
 * 动作全部置于 text 列尾部（内容型弹窗惯例），AlertDialog 按钮槽传空防双动作区。
 *
 * 2026-12-08 说明区可滚动、动作区固定（用户真机截图：v1.0.0.26 的 12 条说明折成 21 行，
 * 「立即下载安装」等按钮被顶出弹窗）。机制：M3 把 text 槽放进 weight(fill=false) 的 Box，
 * 内容超高即被 Surface 裁掉且裁掉的部分点不到。改法见 [UpdateDialogBody]。
 * 设计：docs/superpowers/specs/2026-12-08-update-dialog-scroll-short-notes-design.md §4.1。
 */
@Composable
internal fun NvUpdateAvailableDialog(
    check: UpdateCheckResult.Available,
    currentVersion: String,
    onInstall: () -> Unit,
    onBrowser: () -> Unit,
    onCopyLink: () -> Unit,
    onViewNotes: () -> Unit,
    onIgnore: () -> Unit,
    onLater: () -> Unit,
) {
    // changelog 逐行展示（repo 已按契约折叠为前 N 行）；「有后续被折叠」用 limit+1 探测——
    // 恰好整 N 行时不得误标「已折叠」
    val lines = check.changelog
    val hasMore = NvChangelogExtractor.extract(check.release.body, limit = lines.size + 1).size > lines.size
    AlertDialog(
        onDismissRequest = onLater,
        containerColor = NvColors.GlassFillStrong,
        shape = NvShape.Dialog,
        title = {
            Text(
                stringResource(R.string.update_dialog_new_version, check.release.tagName),
                style = NvTypography.TitleMedium,
            )
        },
        text = {
            UpdateDialogBody(
                check = check,
                lines = lines,
                hasMore = hasMore,
                currentVersion = currentVersion,
                onInstall = onInstall,
                onBrowser = onBrowser,
                onCopyLink = onCopyLink,
                onViewNotes = onViewNotes,
                onIgnore = onIgnore,
                onLater = onLater,
            )
        },
        confirmButton = {},
        dismissButton = {},
    )
}

/**
 * text 槽内容。两种排布，按 text 槽可用高度切换：
 * - **常规**（≥ [PINNED_MIN_HEIGHT]）：说明区吃掉动作区之外的剩余高度，内容超高时在自身内部滚动
 *   （右缘滚动条，复用 [nvVerticalScrollbar]）；内容不超高时高度=内容高、不画滚动条——此时布局
 *   与改造前逐像素一致。动作区（链接/主按钮/次按钮）固定在说明区下方，任何情况下不出弹窗。
 * - **矮窗口**（横屏手机、分屏等）：剩余高度连动作区+几行说明都放不下，改为整列滚动，顺序不变，
 *   按钮滑到底可达（改造前这种窗口下按钮同样溢出且完全不可达）。
 */
@Composable
private fun UpdateDialogBody(
    check: UpdateCheckResult.Available,
    lines: List<String>,
    hasMore: Boolean,
    currentVersion: String,
    onInstall: () -> Unit,
    onBrowser: () -> Unit,
    onCopyLink: () -> Unit,
    onViewNotes: () -> Unit,
    onIgnore: () -> Unit,
    onLater: () -> Unit,
) {
    val scroll = rememberScrollState()
    val notesScroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wholeScroll = maxHeight < PINNED_MIN_HEIGHT
        val availableWidth = maxWidth
        Column(
            // 整列滚动：滚动条必须在 verticalScroll 之外（先挂先画），同 NvBottomSheet 惯例
            Modifier.then(
                if (wholeScroll) {
                    Modifier.nvVerticalScrollbar(scroll, SCROLLBAR_GUTTER_OFFSET).verticalScroll(scroll)
                } else {
                    Modifier
                },
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                stringResource(R.string.update_row_current, currentVersion),
                style = NvTypography.LabelMedium,
                color = NvColors.TextSecondary,
            )
            ChangelogLines(lines = lines, scroll = notesScroll, pinned = !wholeScroll)
            if (hasMore) {
                Text(
                    stringResource(R.string.update_changelog_truncated),
                    style = NvTypography.LabelMedium,
                    color = NvColors.TextSecondary,
                )
            }
            // spec §2.5 防线②（Review Focus 1）：canInstall=false（资产缺位/SUMS 不可得）
            // 不渲染「立即下载安装」，正文下加灰字说明——宁可不装，不做未校验安装
            if (!check.canInstall) {
                Text(
                    stringResource(R.string.update_cannot_verify),
                    style = NvTypography.LabelMedium,
                    color = NvColors.TextSecondary,
                )
            }
            // 链接类出口：下划线小字（明显可点但不与动作钮抢层级）；浏览器下载为
            // spec §2.3 国内可达性出口——canInstall=false 时已提升为主按钮，不重复出
            LinkLine(stringResource(R.string.update_view_full_notes), onViewNotes)
            LinkLine(stringResource(R.string.update_btn_copy_link), onCopyLink)
            if (check.canInstall) {
                LinkLine(stringResource(R.string.update_btn_browser), onBrowser)
            }
            Spacer(Modifier.height(4.dp))
            // 主动作：可校验安装 → 应用内下载安装；否则浏览器下载提升为主出口
            if (check.canInstall) {
                NvPrimaryButton(
                    text = stringResource(R.string.update_btn_install),
                    onClick = onInstall,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                NvPrimaryButton(
                    text = stringResource(R.string.update_btn_browser),
                    onClick = onBrowser,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // 次动作：忽略此版本 / 以后再说（描边胶囊，边界清晰）
            SecondaryActions(
                ignoreText = stringResource(R.string.update_btn_ignore_version),
                laterText = stringResource(R.string.update_btn_later),
                availableWidth = availableWidth,
                onIgnore = onIgnore,
                onLater = onLater,
            )
        }
    }
}

/**
 * 次动作：忽略此版本 / 以后再说。并排放得下时两枚各半宽（与 2026-10-26 返工后的观感一致），放不下时
 * 上下各占一行。
 *
 * 放不下的旧表现是标签在按钮里折行、第二行被 48dp 高的按钮藏掉：1.3 倍系统字号下「忽略此版本」显示成
 * 「忽略此版」，英文默认字号下「Ignore version」只剩「Ignore」（NvUpdateDialogTest 实测钉死）。
 *
 * 判据按真实排版宽度量：较宽的标签 + 按钮左右内边距 ≤ 半宽（留 1dp 余量）。不能用 FlowRow 这类按「最小不可断宽度」
 * 自动换行的布局——汉字逐字可断，最小不可断宽度只有一个字宽，量不出放不下。
 */
@Composable
private fun SecondaryActions(
    ignoreText: String,
    laterText: String,
    availableWidth: Dp,
    onIgnore: () -> Unit,
    onLater: () -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val sideBySide = remember(ignoreText, laterText, availableWidth, density, layoutDirection) {
        if (availableWidth == Dp.Infinity) {
            true
        } else {
            with(density) {
                val contentPadding = with(ButtonDefaults.ContentPadding) {
                    calculateStartPadding(layoutDirection) + calculateEndPadding(layoutDirection)
                }
                // 同 NvSecondaryButton 内 Text 的样式
                val style = NvTypography.BodyMedium.copy(fontWeight = FontWeight.SemiBold)
                val labelWidth = { text: String -> measurer.measure(AnnotatedString(text), style).size.width.toDp() }
                // 留 1dp 余量：sp→px 往返有亚像素舍入，卡在等号上时宁可判「放不下」
                maxOf(labelWidth(ignoreText), labelWidth(laterText)) + contentPadding + NvSpacing.S / 2 <=
                    availableWidth / 2 - 1.dp
            }
        }
    }
    if (sideBySide) {
        Row(horizontalArrangement = Arrangement.spacedBy(NvSpacing.S)) {
            NvSecondaryButton(text = ignoreText, onClick = onIgnore, modifier = Modifier.weight(1f))
            NvSecondaryButton(text = laterText, onClick = onLater, modifier = Modifier.weight(1f))
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(NvSpacing.S)) {
            NvSecondaryButton(text = ignoreText, onClick = onIgnore, modifier = Modifier.fillMaxWidth())
            NvSecondaryButton(text = laterText, onClick = onLater, modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * 更新说明区（2026-10-26：逐条 1、2、3 编号——用户反馈无分点不好读）。
 * [pinned]=常规排布：weight(fill=false) 取剩余高度，超高时区内滚动；否则（整列滚动）不设高度约束。
 */
@Composable
private fun ColumnScope.ChangelogLines(lines: List<String>, scroll: ScrollState, pinned: Boolean) {
    Column(
        modifier = if (pinned) {
            Modifier
                .weight(1f, fill = false)
                .nvVerticalScrollbar(scroll, SCROLLBAR_GUTTER_OFFSET)
                .verticalScroll(scroll)
        } else {
            Modifier
        },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        lines.forEachIndexed { i, line ->
            Text(
                "${i + 1}. $line",
                style = NvTypography.BodyMedium,
                color = NvColors.TextPrimary,
            )
        }
    }
}

/**
 * 常规排布所需的最小 text 槽高度。取值依据（NvUpdateDialogTest 同口径实测，dp）：
 * - 标准字号、短说明：说明区以外的固定部分 304 = 版本行 24（18 + 间距 6）+ 说明区下方间距 6 +
 *   三行链接 156（每行 48 = Material 按钮的最小触摸目标高度，TextButton 自身的 40 在其内）+
 *   主按钮前的 16（间距 6 + 4dp Spacer + 间距 6）+ 主按钮 48 + 间距 6 + 次按钮行 48；
 * - 最坏情况：1.5 倍字号（文字行随 sp 变高，按钮与链接行高度不变）+ 两行灰字（「已折叠」「无法校验」）
 *   + 次按钮上下排（多 56），约 435。
 * 再留说明区至少 2 行（最大字号下约 72）→ 约 507，取 520。说明不超高时两种排布渲染结果完全相同
 * （整列滚动的滚动量为 0），所以阈值只影响「放不下时谁滚动」：text 槽低于 520dp 的（横屏手机、分屏、
 * 小窗）一律整列滚动，按钮滑到底可达，不会出现说明区被动作区挤到只剩几 dp 的情况。
 */
private val PINNED_MIN_HEIGHT = 520.dp

/**
 * 滚动条拇指右移量。默认位置是贴滚动区右缘内缩 3dp，而这里的正文和按钮都顶到右缘，会压住每行最后一个字的
 * 一小条。M3 text 槽右侧有 24dp 留白：拇指左缘 = 右缘 − 6dp + 偏移，偏移 16.5dp 时拇指占
 * [右缘 + 10.5, 右缘 + 13.5]，落在留白正中——不压字，也不挤窄正文（加 end 内边距会改变换行）。
 */
private val SCROLLBAR_GUTTER_OFFSET = 16.5.dp

/** 链接行：下划线 + 主色小字（2026-10-26 用户反馈「按钮没边界看不出可点」——链接类用
 *  网页惯例下划线标识，动作类走描边/填充按钮，两类都可辨识） */
@Composable
private fun LinkLine(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(0.dp)) {
        Text(
            text,
            style = NvTypography.LabelMedium.copy(textDecoration = TextDecoration.Underline),
            color = NvColors.Primary,
        )
    }
}

/** 「安装未知应用」授权说明弹窗（spec §2.5：去授权 → 返回 App onResume 复查 → 就绪即续装）。 */
@Composable
internal fun NvUpdatePermissionDialog(
    onGrant: () -> Unit,
    onLater: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onLater,
        containerColor = NvColors.GlassFillStrong,
        shape = NvShape.Dialog,
        title = {
            Text(stringResource(R.string.update_need_perm_title), style = NvTypography.TitleMedium)
        },
        text = {
            Text(
                stringResource(R.string.update_need_perm_body),
                style = NvTypography.BodyMedium,
                color = NvColors.TextSecondary,
            )
        },
        confirmButton = {
            TextButton(onClick = onGrant) {
                Text(
                    stringResource(R.string.update_btn_grant),
                    color = NvColors.Primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onLater) {
                Text(stringResource(R.string.update_btn_later), color = NvColors.TextSecondary)
            }
        },
    )
}
