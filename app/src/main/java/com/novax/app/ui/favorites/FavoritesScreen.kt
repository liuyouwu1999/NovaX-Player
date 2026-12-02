@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.novax.app.ui.favorites

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.novax.app.R
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.ui.components.NvBottomSheet
import com.novax.app.ui.components.NvEmptyState
import com.novax.app.ui.components.NvPosterCard
import com.novax.app.ui.components.NvSearchBar
import com.novax.app.ui.components.NvShape
import com.novax.app.ui.components.NvSheetListItem
import com.novax.app.ui.components.NvSpacing
import com.novax.app.ui.components.NvTopBar
import com.novax.app.ui.components.NvTypography
import com.novax.app.ui.components.nvBarCollapse
import com.novax.app.ui.components.rememberNvBarCollapseState
import com.novax.app.ui.components.rememberNvGridScrolled
import com.novax.app.ui.files.NvFilesDeepLink
import com.novax.app.ui.glass.LocalNvGlassEnv
import com.novax.app.ui.glass.NvGlassEnv
import com.novax.app.ui.glass.nvGlassSource
import com.novax.app.ui.glass.rememberNvGlassBottomPadding
import com.novax.app.ui.glass.rememberNvTopBarInset
import com.novax.app.ui.theme.NvColors

/**
 * 收藏页（收藏页与NAS文件管理 T7，设计 §5.4 全屏路由页）：
 * 顶栏玻璃（返回 + 标题 + 搜索 + ⋯排序抽屉）+ 2~3 列响应式网格（文件/文件夹混排，
 * 文件夹徽标卡）；点击分流与首页收藏 rail 共用 [openFavoriteRouted]（FOLDER → 深链跳目录、
 * 文件 → 播放失败 toast 不删收藏）；长按玻璃抽屉（取消收藏 / 打开所在文件夹 / 显示信息）。
 * 玻璃只复用既有组件（NvTopBar/NvSearchBar/NvBottomSheet/NvPosterCard），零新造样式。
 */
@Composable
fun FavoritesScreen(
    onBack: () -> Unit,
    onOpenFolder: (NvFilesDeepLink.Target) -> Unit,
) {
    val context = LocalContext.current
    val vm: FavoritesViewModel = viewModel(factory = FavoritesViewModel.factory(context.applicationContext))
    val state by vm.state.collectAsState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current

    val gridState = rememberLazyGridState()
    val scrolled by rememberNvGridScrolled(gridState)
    val barCollapsed by rememberNvBarCollapseState(gridState)
    val glassBottom = rememberNvGlassBottomPadding()
    val topInset = rememberNvTopBarInset()
    val glassEnv = LocalNvGlassEnv.current

    var sortSheetOpen by remember { mutableStateOf(false) }
    var sheetFav by remember { mutableStateOf<FavoriteEntity?>(null) }
    var infoFav by remember { mutableStateOf<FavoriteEntity?>(null) }

    val missingFileText = stringResource(R.string.fav_file_missing_toast)
    val unfavoritedToast = stringResource(R.string.home_unfavorited_toast)

    fun toast(msg: String) = android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()

    Box(Modifier.fillMaxSize().background(NvColors.Background)) {
        when {
            // 空态（无任何收藏）：占位引导文案（入口兜底是文件页顶栏星标，T8 接线）
            state.total == 0 -> NvEmptyState(
                icon = Icons.Outlined.FolderOpen,
                title = stringResource(R.string.fav_empty_title),
                description = stringResource(R.string.fav_empty_desc),
                modifier = Modifier.fillMaxSize().padding(top = topInset),
            )
            state.rows.isEmpty() -> NvEmptyState(
                icon = Icons.Outlined.Search,
                title = stringResource(R.string.fav_search_no_match),
                modifier = Modifier.fillMaxSize().padding(top = topInset),
            )
            else -> FavoritesGrid(
                rows = state.rows,
                gridState = gridState,
                glassEnv = glassEnv,
                topInset = topInset,
                glassBottom = glassBottom,
                onClick = { fav ->
                    val target = vm.favoriteTargetOf(fav)
                    openFavoriteRouted(
                        context = context,
                        scope = scope,
                        fav = fav,
                        folderTarget = target,
                        onGoToFiles = { onOpenFolder(requireNotNull(target)) },
                        missingFileText = missingFileText,
                    )
                },
                onLongClick = { fav ->
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    sheetFav = fav
                },
            )
        }

        // 悬浮顶栏两态（文件页三态同款裁剪）：搜索 NvSearchBar / 常规 NvTopBar
        if (state.searchActive) {
            NvSearchBar(
                query = state.query,
                onQueryChange = vm::onQueryChange,
                onClose = vm::exitSearch,
                placeholder = stringResource(R.string.fav_search_hint),
            )
        } else {
            NvTopBar(
                title = stringResource(R.string.fav_title),
                onBack = onBack,
                modifier = Modifier.nvBarCollapse(barCollapsed),
                scrolled = scrolled,
                actions = listOf {
                    IconButton(onClick = { vm.enterSearch() }, Modifier.size(48.dp)) {
                        Icon(
                            Icons.Outlined.Search,
                            stringResource(R.string.fav_cd_search),
                            Modifier.size(24.dp),
                            tint = NvColors.TextPrimary,
                        )
                    }
                    IconButton(onClick = { sortSheetOpen = true }, Modifier.size(48.dp)) {
                        Icon(
                            Icons.Outlined.MoreVert,
                            stringResource(R.string.fav_cd_sort),
                            Modifier.size(24.dp),
                            tint = NvColors.TextPrimary,
                        )
                    }
                },
            )
        }
    }

    // ⋯ 排序抽屉（设计 §5.4：收藏时间/名称 × 升降；文件夹恒置顶恒生效，无开关）
    if (sortSheetOpen) {
        NvBottomSheet(onDismiss = { sortSheetOpen = false }) {
            NvFavoriteSortMode.entries.forEach { mode ->
                NvSheetListItem(
                    text = stringResource(mode.labelRes),
                    selected = state.sortMode == mode,
                    onClick = {
                        vm.setSortMode(mode)
                        sortSheetOpen = false
                    },
                )
            }
        }
    }

    // 长按玻璃抽屉（设计 §5.4）：取消收藏 / 打开所在文件夹（文件与文件夹都提供）/ 显示信息
    sheetFav?.let { fav ->
        val folderTarget = vm.favoriteTargetOf(fav)
        NvBottomSheet(onDismiss = { sheetFav = null }) {
            NvSheetListItem(stringResource(R.string.home_unfavorite)) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                vm.unfavorite(fav)
                toast(unfavoritedToast)
                sheetFav = null
            }
            // 目标不可推导（LOCAL 源已删/远程直链）→ 隐藏（首页长按同口径）
            folderTarget?.let { target ->
                NvSheetListItem(stringResource(R.string.home_open_folder)) {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onOpenFolder(target)
                    sheetFav = null
                }
            }
            NvSheetListItem(stringResource(R.string.fav_show_info)) {
                infoFav = fav
                sheetFav = null
            }
            NvSheetListItem(stringResource(R.string.misc_cancel)) { sheetFav = null }
        }
    }

    // 显示信息（玻璃抽屉）：标题 / 大小（收藏快照或 stat 回填后）/ 路径
    infoFav?.let { fav ->
        NvBottomSheet(onDismiss = { infoFav = null }) {
            InfoRow(stringResource(R.string.fav_info_title), fav.title)
            InfoRow(
                stringResource(R.string.fav_info_size),
                fav.sizeBytes?.takeIf { it >= 0 }
                    ?.let { Formatter.formatShortFileSize(context, it) }
                    ?: stringResource(R.string.detail_unknown),
            )
            InfoRow(stringResource(R.string.detail_info_path), fav.path)
            Spacer(Modifier.height(NvSpacing.S))
        }
    }
}

/** 网格主体（BoxWithConstraints 口径对齐库页；2~3 列响应式 = 窄屏 2 / 其余 3，设计 §5.4） */
@Composable
private fun FavoritesGrid(
    rows: List<FavoriteCard>,
    gridState: LazyGridState,
    glassEnv: NvGlassEnv?,
    topInset: androidx.compose.ui.unit.Dp,
    glassBottom: androidx.compose.ui.unit.Dp,
    onClick: (FavoriteEntity) -> Unit,
    onLongClick: (FavoriteEntity) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 设计 §5.4「2~3 列响应式」：窄屏（<360dp）2 列，其余 3 列（库页网格惯例同族口径）
        val columns = if (maxWidth.value < 360f) 2 else 3
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            // background 在 source 之后：栏后仅有页背景的区域也要有源像素（spec §9 落地实测）
            modifier = Modifier.fillMaxSize().nvGlassSource(glassEnv).background(NvColors.Background),
            // 真机验收反馈（vivo，2026-12-02）：卡片贴死屏幕左缘 + 标题从屏边起排——
            // 补左右留白并对齐库页网格惯例（start/end NvSpacing.L + 平铺 spacedBy，
            // 卡片填满格位而非固定 110dp 居中）
            contentPadding = PaddingValues(
                start = NvSpacing.L,
                top = topInset,
                end = NvSpacing.L,
                bottom = NvSpacing.XL + glassBottom,
            ),
            horizontalArrangement = Arrangement.spacedBy(NvSpacing.M),
            verticalArrangement = Arrangement.spacedBy(NvSpacing.M),
        ) {
            items(rows, key = { it.key }) { card ->
                if (card.isFolder) {
                    NvFavoriteFolderCard(
                        title = card.title,
                        onClick = { onClick(card.entity) },
                        onLongClick = { onLongClick(card.entity) },
                    )
                } else {
                    NvPosterCard(
                        title = card.title,
                        posterFile = card.thumbPath?.let { java.io.File(it) },
                        onClick = { onClick(card.entity) },
                        onLongClick = { onLongClick(card.entity) },
                    )
                }
            }
        }
    }
}

/**
 * 文件夹收藏卡（首页收藏 rail 与收藏页共用「按 kind 出卡」，设计 §5.4）：与 NvPosterCard
 * 同解剖（2:3 海报位 + 单行标题），封面位 = 居中文件夹徽标（占位底同 NvPosterFallback 的
 * Skeleton 口径）。
 */
@Composable
internal fun NvFavoriteFolderCard(
    title: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    // 长按 = 操作菜单唯一入口（NvPosterCard 同口径）；onLongClick null 时退化为单击
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Column(modifier.widthIn(min = 110.dp).then(clickModifier)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(NvShape.Poster)
                .background(NvColors.Skeleton),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Outlined.Folder,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
                tint = NvColors.TextSecondary,
            )
        }
        Spacer(Modifier.height(NvSpacing.S))
        Text(
            title,
            style = NvTypography.LabelMedium,
            color = NvColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 信息抽屉单行（标签 + 值；长串路径截断省略） */
@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = NvSpacing.L, vertical = NvSpacing.S)) {
        Text(
            label,
            style = NvTypography.LabelMedium,
            color = NvColors.TextSecondary,
            modifier = Modifier.width(64.dp),
        )
        Text(
            value,
            style = NvTypography.BodyMedium,
            color = NvColors.TextPrimary,
            modifier = Modifier.weight(1f),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
