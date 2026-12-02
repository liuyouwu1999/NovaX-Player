package com.novax.app.ui.favorites

import android.content.Context
import android.widget.Toast
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.WatchHistoryEntity
import com.novax.app.data.privacy.NvPrivacyAccess
import com.novax.app.player.NvHistoryDirect
import com.novax.app.ui.files.NvFilesDeepLink
import com.novax.app.ui.home.NvPlaybackLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 收藏行点击分流**执行**（收藏页与NAS文件管理 T7，设计 §5.4）：首页收藏 rail 与收藏页
 * 共用本函数（判定走 [favoriteRouteOf]），两处 UI 不得各自实现分流（简报不可缩水项）。
 *
 * 行为口径（与被废除的 openRealFavorite「死收藏自动清理」相对）：
 * - PLAY_FILE：隐私口径续播链（NvHistoryDirect 三级查历史，无则从头）→ resumeFrom；
 *   播放失败由播放器错误层呈现——**永不静默删收藏**（想删走长按取消收藏）；
 * - FOLDER：NvFilesDeepLink 事件槽 + onGoToFiles（首页=switchTab、收藏页=pop+switchTab）；
 * - DEAD_LOCAL_FILE / UNROUTABLE：toast 可行动文案（文件不存在：可能已被移动或删除），
 *   收藏行原样保留（本地缺失是零网络 stat 实证；NAS 失效行等播放器报错）；
 * - MOCK：忽略（mock 已退役的历史遗留收藏）。
 *
 * [missingFileText] 由调用方组合期解析（R.string.fav_file_missing_toast）——本函数非
 * 组合上下文，不持资源解析。
 */
fun openFavoriteRouted(
    context: Context,
    scope: CoroutineScope,
    fav: FavoriteEntity,
    folderTarget: NvFilesDeepLink.Target?,
    onGoToFiles: () -> Unit,
    missingFileText: String,
) {
    when (favoriteRouteOf(fav, folderTarget)) {
        NvFavoriteRoute.FOLDER -> {
            // 判定层保证 FOLDER ⇔ folderTarget 非空；put 后宿主切文件页消费
            NvFilesDeepLink.put(requireNotNull(folderTarget))
            onGoToFiles()
        }
        NvFavoriteRoute.DEAD_LOCAL_FILE, NvFavoriteRoute.UNROUTABLE ->
            Toast.makeText(context, missingFileText, Toast.LENGTH_LONG).show()
        NvFavoriteRoute.MOCK -> Unit
        NvFavoriteRoute.PLAY_FILE -> scope.launch {
            // 隐私口径（Task 14）：getForResume 只查明文行——锁定内容的历史行在 hash 键上，
            // 改走三级链（明文 → hash 行解密 → 会话内进度）；fav 已在上游数据层解密为明文形态
            val hist = NvHistoryDirect.findForPlayback(
                MediaDb.get(context.applicationContext),
                NvPrivacyAccess.get(context.applicationContext),
                fav.sourceId,
                fav.path,
            )
            val entity = hist ?: WatchHistoryEntity(
                sourceId = fav.sourceId,
                sourceType = null,
                path = fav.path,
                title = fav.title,
                kind = fav.kind,
                positionMs = 0L,
                durationMs = 0L,
                watchedAt = 0L,
            )
            NvPlaybackLauncher.resumeFrom(context, entity)
        }
    }
}
