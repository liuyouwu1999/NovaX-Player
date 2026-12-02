@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)

package com.novax.app.ui.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.novax.app.R
import com.novax.app.data.NvPaths
import com.novax.app.data.fileops.NvFileOpsPolicy
import com.novax.app.ui.components.NvEmptyState
import com.novax.app.ui.components.NvErrorState
import com.novax.app.ui.components.NvPrimaryButton
import com.novax.app.ui.components.NvSkeletonListRow
import com.novax.app.ui.components.NvSpacing
import com.novax.app.ui.components.NvTopBar
import com.novax.app.ui.components.NvTypography
import com.novax.app.ui.components.text
import com.novax.app.ui.glass.LocalNvGlassEnv
import com.novax.app.ui.glass.NvGlassBar
import com.novax.app.ui.glass.nvGlassSource
import com.novax.app.ui.glass.rememberNvTopBarInset
import com.novax.app.ui.theme.NvColors

// ============================================================
// 「移动到…」目录选择器（收藏页与NAS文件管理 T5，设计 §5.3）
// 独立状态：VM 侧 _movePicker（repo.list 直列，不污染主浏览状态）；本文件只放状态模型、
// 落点判定纯函数与全屏玻璃选择器 UI。玻璃组件全部复用既有（NvGlassBar/NvTopBar/NvBreadcrumb/
// NvFileRow/NvPrimaryButton/NvErrorState/NvEmptyState），零新造样式。
// ============================================================

/**
 * 「移动到…」目录选择器状态（VM 独立 StateFlow，idle = null）。
 * [dirPath] 为 picker 当前目录的源内统一路径（根 = ""，与主浏览 currentDirPath 同口径）；
 * [entries] 只含目录行（文件不可作为落点，也不能进入）。
 */
data class NvMovePickerState(
    val sourceId: Long,
    val breadcrumb: List<String> = emptyList(),   // 相对源根（不含「根」），与主浏览面包屑同口径
    val dirPath: String = "",                     // = breadcrumb.fold("") { acc, seg -> NvPaths.join(acc, seg) }
    val entries: List<NvFileEntry> = emptyList(), // 仅目录
    val loading: Boolean = true,
    val error: NvWizardError? = null,
)

/**
 * 文件写入口可用性单点收口（T5，设计 §5.3）：长按菜单 / 多选底栏 / 工具抽屉新建文件夹 /
 * 目录选择器全部走本函数，避免各处重复协议判断。
 * - SMB/WebDAV/SFTP/LOCAL 可写；**SMB 虚拟根（未选共享）与 /@share 虚拟前缀整源禁写**
 *   （[NvFileOpsPolicy.isWritableSmbPath]，与 T2 协议层门控同源）；
 * - Jellyfin 无文件写能力（隐藏全部写项，不置灰——灰项会误导为「暂时不可用」）。
 * [targetPath]：条目操作为条目路径，新建文件夹为当前目录路径。
 */
internal object NvWriteAccess {
    fun isWritable(source: NvSource?, targetPath: String): Boolean {
        val protocol = source?.protocol ?: return false
        return when (protocol) {
            NvProtocol.SMB -> NvFileOpsPolicy.isWritableSmbPath(source.entity.shareOrPath, targetPath)
            NvProtocol.WebDav, NvProtocol.SFTP, NvProtocol.Local -> true
            NvProtocol.Jellyfin -> false
        }
    }
}

/** 「移动到…」落点禁用原因（UI 提示 + 确认按钮禁用的唯一判据） */
internal enum class NvMoveBlockReason(val hintRes: Int) {
    INTO_SELF(R.string.files_move_into_self),
    CROSS_SHARE(R.string.files_move_cross_share),
}

/**
 * 「移动到…」落点判定（设计 §5.3）：防环 = 任一条目命中 [NvFileOpsPolicy.isMoveIntoSelf]
 * （目标在来源子树内或精确相等）；SMB 限同共享 = [NvFileOpsPolicy.sameSmbShare] false。
 * 双命中时防环优先（提示更贴近用户实际误操作）。纯函数，JVM 单测锚定。
 */
internal object NvMoveTargetPolicy {
    fun blockReason(
        protocol: NvProtocol?,
        smbShareOrPath: String?,
        sources: List<NvFileEntry>,
        targetDirPath: String,
    ): NvMoveBlockReason? {
        if (sources.any { NvFileOpsPolicy.isMoveIntoSelf(it.path, targetDirPath) }) {
            return NvMoveBlockReason.INTO_SELF
        }
        if (protocol == NvProtocol.SMB && !NvFileOpsPolicy.sameSmbShare(smbShareOrPath, targetDirPath)) {
            return NvMoveBlockReason.CROSS_SHARE
        }
        return null
    }
}

/** 目录条目路径 → 面包屑段（选择器下钻/回退共用，与主浏览同口径按 path 拆段） */
internal fun nvBreadcrumbOfDirPath(dirPath: String): List<String> =
    NvPaths.normalize(dirPath).trim('/').split('/').filter { it.isNotEmpty() }

/**
 * 全屏玻璃目录选择器（「移动到…」）：顶栏玻璃返回+标题、面包屑可点回上级、仅目录行
 * （点击进入）、空态/错误态、底部玻璃主按钮「移到这里」+ 禁用原因提示。
 * 返回键：非根目录先回上一级，根目录关闭选择器（优先于浏览器「上一级目录」）。
 */
@Composable
internal fun NvMovePickerScreen(
    picker: NvMovePickerState,
    source: NvSource?,
    movingEntries: List<NvFileEntry>,
    writeBusy: Boolean,
    onNavigate: (List<String>) -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onConfirm: () -> Unit,
) {
    val topInset = rememberNvTopBarInset()
    val blocked = NvMoveTargetPolicy.blockReason(
        protocol = source?.protocol,
        smbShareOrPath = source?.entity?.shareOrPath,
        sources = movingEntries,
        targetDirPath = picker.dirPath,
    )
    BackHandler {
        if (picker.breadcrumb.isEmpty()) onClose() else onNavigate(picker.breadcrumb.dropLast(1))
    }
    Box(Modifier.fillMaxSize().background(NvColors.Background)) {
        Column(Modifier.fillMaxSize()) {
            // 面包屑等页头随悬浮顶栏下移避让（与主浏览同款布局）
            Column(Modifier.padding(top = topInset)) {
                NvBreadcrumb(
                    listOf(stringResource(R.string.files_root)) + picker.breadcrumb,
                    onSelect = { depth ->
                        onNavigate(if (depth <= 0) emptyList() else picker.breadcrumb.take(depth))
                    },
                )
            }
            Box(Modifier.weight(1f)) {
                val glassEnv = LocalNvGlassEnv.current
                val bottomBarRoom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                    NvSpacing.XXL + 48.dp + NvSpacing.L
                when {
                    picker.error != null -> NvErrorState(
                        title = stringResource(R.string.files_browser_error_title),
                        message = stringResource(
                            R.string.files_err_join,
                            picker.error.title.text(),
                            picker.error.message.text(),
                        ),
                        retrying = picker.loading,
                        onRetry = onRetry,
                    )
                    picker.loading -> Column { repeat(8) { NvSkeletonListRow(leadingSize = 40.dp) } }
                    picker.entries.isEmpty() -> NvEmptyState(
                        Icons.Outlined.FolderOff,
                        stringResource(R.string.files_move_no_subdirs),
                        stringResource(R.string.files_move_no_subdirs_hint),
                    )
                    else -> LazyColumn(
                        modifier = Modifier.nvGlassSource(glassEnv),
                        contentPadding = PaddingValues(top = NvSpacing.S, bottom = bottomBarRoom),
                    ) {
                        items(picker.entries, key = { it.path }) { e ->
                            NvFileRow(
                                e = e,
                                onClick = { onNavigate(nvBreadcrumbOfDirPath(e.path)) },
                                onLongClick = {},
                            )
                            HorizontalDivider(color = NvColors.Divider, thickness = 1.dp)
                        }
                    }
                }
            }
        }
        // 悬浮玻璃顶栏（放在内容之后：Box 后声明绘制在上）
        NvTopBar(
            title = stringResource(R.string.files_move_to),
            onBack = onClose,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        // 底部玻璃主按钮：落点禁用时同位置给出原因，按钮置灰
        NvGlassBar(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            Column(
                Modifier
                    // 避让应用级悬浮底栏胶囊（T8 冒烟实锤：仅 navigationBarsPadding 时按钮
                    // 与胶囊同带重叠，点击被 tab 吞掉且 FileBrowser 重建清空 entries ——
                    // 用与全仓一致的 rememberNvGlassBottomPadding 抬到胶囊上方）
                    .padding(bottom = com.novax.app.ui.glass.rememberNvGlassBottomPadding())
                    .navigationBarsPadding()
                    .padding(horizontal = NvSpacing.L, vertical = NvSpacing.S),
            ) {
                blocked?.let { reason ->
                    Text(
                        stringResource(reason.hintRes),
                        style = NvTypography.LabelMedium,
                        color = NvColors.Error,
                    )
                    Spacer(Modifier.height(NvSpacing.XS))
                }
                NvPrimaryButton(
                    text = stringResource(R.string.files_move_here),
                    onClick = onConfirm,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = blocked == null && !writeBusy && !picker.loading &&
                        picker.error == null && movingEntries.isNotEmpty(),
                )
            }
        }
    }
}
