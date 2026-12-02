package com.novax.app.ui.favorites

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.novax.app.data.NvGraph
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.privacy.NvFavoriteCipherRows
import com.novax.app.data.privacy.NvFavoriteDirect
import com.novax.app.data.privacy.NvPrivacyAccess
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import com.novax.app.data.privacy.NvPrivacyListFilter
import com.novax.app.ui.files.favoriteTargetOf as sharedFavoriteTargetOf
import com.novax.app.ui.home.NvPlaybackLauncher
import com.novax.app.ui.home.favoriteKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 收藏页 UI 状态（收藏页与NAS文件管理 T7，设计 §5.4）：rows 恒为隐私过滤后
 * （解密展示 + 锁定/解不开滤除 fail-closed）+ 搜索过滤 + 排序后的展示清单；
 * [total] 为过滤前总数（空态与「搜索无命中」的区分判据）。
 */
data class FavoritesUiState(
    val rows: List<FavoriteCard> = emptyList(),
    val total: Int = 0,
    val searchActive: Boolean = false,
    val query: String = "",
    val sortMode: NvFavoriteSortMode = NvFavoriteSortMode.ADDED_DESC,
)

/**
 * 收藏页 VM（收藏页与NAS文件管理 T7，设计 §5.4）：
 * - 数据 = favoriteDao.observeAllWithThumb + 首页同款隐私过滤（解密展示 + 锁定滤除
 *   fail-closed，密文行解密后按明文键回查 JOIN 缩略图）——口径与 HomeViewModel.favoritesWithScan
 *   共用同一纯函数层（NvPrivacyListFilter + NvFavoriteCoverChain），两处不各自实现；
 * - 封面链只接 1/2 级（JOIN → sizeBytes 旁路缓存，LOCAL 反查），**3 级 stat 兜底仅本页接线**
 *   （首页永不发起 stat/网络，简报红线）；stat 成功回填 sizeBytes 入库，Room 失效广播驱动
 *   列表重放 → 2 级旁路查询自然生效，无需手补 UI 态；
 * - stat 节流 = 进入本页（VM 存活窗）批量、会话 memo（[statMemo]）防重复；失败（源离线等）
 *   静默留 null——memo 记到 VM 生命周期末，退出重进 = 新 VM = 下次再试（设计 §5.4 口径）。
 */
class FavoritesViewModel(
    private val appContext: Context,
    /** 展示解密密文（FilesViewModel.ledgerCipher 同款测试缝：单测注入固定密钥软算法） */
    internal val displayCipher: NvPrivacyCipher = NvPrivacyCrypto.keystoreCipher(),
    /** 3 级 stat 单文件大小（默认走仓库门面 fileSizeBlocking，显式切 IO 防主线程阻塞） */
    private val statSizeOf: suspend (SourceEntity, String) -> Long = { source, path ->
        withContext(Dispatchers.IO) { NvGraph.repository().fileSizeBlocking(source, path) }
    },
) : ViewModel() {

    private val db = MediaDb.get(appContext)
    private val favoriteDao = db.favoriteDao()
    private val mediaItemDao = db.mediaItemDao()
    private val sourceDao = db.sourceDao()
    private val privacy = NvPrivacyAccess.get(appContext)

    /** 搜索/排序为页内态（设计未要求持久化；默认收藏时间降序 = DAO 原序） */
    private val searchActive = MutableStateFlow(false)
    private val query = MutableStateFlow("")
    private val sortMode = MutableStateFlow(NvFavoriteSortMode.ADDED_DESC)

    /** 会话 stat memo（VM 层 MutableSet，简报口径）：键 = "sid:plainPath"；成功与失败都记 */
    private val statMemo: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** sources 流最新快照（LOCAL 反查 + 跳目录目标推导共用；emit 时顺带刷新） */
    @Volatile
    private var cachedSources: List<SourceEntity> = emptyList()

    /** 隐私过滤 + 封面链 1/2 级解析后的卡片清单（搜索/排序之前；VM 存活窗内随 DB 变更重放） */
    val cards: StateFlow<List<FavoriteCard>> = combine(
        favoriteDao.observeAllWithThumb(),
        sourceDao.observeAll(),
    ) { favs, sources ->
        cachedSources = sources
        buildCards(favs, sources)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val state: StateFlow<FavoritesUiState> = combine(
        cards,
        searchActive,
        query,
        sortMode,
    ) { cardsValue, active, q, mode ->
        FavoritesUiState(
            rows = sortFavoriteCards(filterFavoriteCards(cardsValue, q), mode),
            total = cardsValue.size,
            searchActive = active,
            query = q,
            sortMode = mode,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FavoritesUiState())

    init {
        // 3 级 stat 兜底（仅收藏页）：进入本页（VM 存活窗）对缺值 NAS 文件行批量补 stat。
        // collect 串行消费（StateFlow conflate）——同一时刻至多一批在途，天然防并发重复；
        // 回填写库触发的重放里目标行已带 sizeBytes，收敛为空转。
        viewModelScope.launch {
            cards.collect { list -> statBackfillMissing(list) }
        }
    }

    // ---------- 数据管线（与首页同口径） ----------

    /**
     * 隐私过滤（解密展示 + 锁定/解不开滤除 fail-closed）→ 密文行 JOIN 补查 → 封面链
     * 1/2 级 → FavoriteCard。口径逐行对齐 HomeViewModel.favoritesWithScan（同款 mapNotNull
     * 解密 + filter 键对 + wasCipher 补查），封面链共用 [resolveFavoriteCover] 纯函数。
     */
    private suspend fun buildCards(
        favs: List<com.novax.app.data.db.FavoriteWithThumb>,
        sources: List<SourceEntity>,
    ): List<FavoriteCard> {
        // 隐私口径（Task 14）：密文收藏行解密展示（失败 fail-closed 滤掉）+ 锁定行滤掉
        val visible = favs.mapNotNull { f ->
            NvPrivacyListFilter.decryptDisplay(displayCipher, f.favorite)?.let {
                f.copy(favorite = it) to NvFavoriteCipherRows.isCiphered(f.favorite)
            }
        }.let { pairs ->
            NvPrivacyListFilter.filter(pairs, privacy) { it.first.favorite.sourceId to it.first.favorite.path }
        }
        val locals = localRootsOf(sources)
        return visible.map { (f, wasCipher) ->
            // JOIN 按 hash path 落空的缩略图按明文键回查（仅原密文且仍缺图的 NAS 行，首页同款）
            val joinThumb = if (!wasCipher || f.thumbnailPath != null || f.favorite.sourceId == null) {
                f.thumbnailPath
            } else {
                runCatching {
                    mediaItemDao.findByKey(f.favorite.sourceId, f.favorite.path)?.thumbnailPath
                }.getOrNull()
            }
            val cover = resolveFavoriteCover(
                NvFavoriteCoverInput(
                    sourceId = f.favorite.sourceId,
                    path = f.favorite.path,
                    kind = f.favorite.kind,
                    sizeBytes = f.favorite.sizeBytes,
                    joinThumb = joinThumb,
                ),
                locals,
                mediaItemsLookup = { sid, rel ->
                    runCatching { mediaItemDao.findByKey(sid, rel)?.thumbnailPath }.getOrNull()
                },
                bypassLookup = ::bypassThumbOf,
            )
            FavoriteCard(
                key = favoriteKey(f.favorite.sourceId, f.favorite.path),
                title = f.favorite.title,
                isFolder = f.favorite.kind == FavoriteEntity.KIND_FOLDER,
                kind = f.favorite.kind,
                thumbPath = cover,
                entity = f.favorite,
            )
        }
    }

    /**
     * 文件页旁路封面只读回退（口径同 HomeViewModel.browserBypassThumb）：纯磁盘零网络
     * （一次 stat + md5，键一律经 [com.novax.app.data.thumb.ThumbCache.browserThumbFile]）。
     */
    private fun bypassThumbOf(sourceId: Long, relPath: String, sizeBytes: Long): String? {
        val f = com.novax.app.data.thumb.ThumbCache.browserThumbFile(appContext, sourceId, relPath, sizeBytes)
        return if (f.isFile && f.length() > 0) f.absolutePath else null
    }

    // ---------- 3 级 stat 兜底（仅收藏页接线，设计 §5.4） ----------

    /**
     * 对缺值 NAS 文件行批量 stat → 成功 [NvFavoriteDirect.backfillSizeIfAbsent]（hash+plain
     * 双口径入库，密文行的真实路径 = 本管线已解密的展示路径）。失败（源离线/未知大小 -1）
     * 静默留 null 下次进页再试；memo 记本 VM 生命周期，绝不弹错。目标行纯函数
     * [statBackfillTargets]（LOCAL 老收藏不进——由文件页列目录懒自愈回填）。
     */
    private suspend fun statBackfillMissing(list: List<FavoriteCard>) {
        val targets = statTargetsOf(list)
        if (targets.isEmpty()) return
        for (card in targets) {
            val fav = card.entity
            val memoKey = (fav.sourceId?.toString() ?: "local") + ":" + fav.path
            if (!statMemo.add(memoKey)) continue   // 本会话已尝试（含失败），防重复 stat
            val src = runCatching { sourceDao.getById(fav.sourceId!!) }.getOrNull() ?: continue
            // 负值 = 失败/未知（WebDAV 无 getcontentlength 哨兵 -1）不入库——T4 同口径：
            // 负值写进 IS NULL 守卫行会被「锁死」成已知值；0 是合法已知值（空文件）照记
            val size = runCatching { statSizeOf(src, fav.path) }.getOrNull() ?: continue
            if (size < 0) continue
            runCatching { NvFavoriteDirect.backfillSizeIfAbsent(db, fav.sourceId, fav.path, size) }
        }
    }

    /** stat 目标卡片行（判定收口在纯函数 [statBackfillTargets]，VM 只做行映射） */
    private fun statTargetsOf(list: List<FavoriteCard>): List<FavoriteCard> {
        val inputs = list.map {
            NvFavoriteCoverInput(it.entity.sourceId, it.entity.path, it.kind, it.entity.sizeBytes, null)
        }
        val targets = statBackfillTargets(inputs).toSet()
        return list.filterIndexed { i, _ -> inputs[i] in targets }
    }

    // ---------- UI 动作 ----------

    fun enterSearch() {
        searchActive.value = true
    }

    fun exitSearch() {
        searchActive.value = false
        query.value = ""
    }

    fun onQueryChange(text: String) {
        query.value = text
    }

    fun setSortMode(mode: NvFavoriteSortMode) {
        sortMode.value = mode
    }

    /** 长按「取消收藏」：hash+plain 双口径删（明文行与密文行都清），Room 广播即时刷新 */
    fun unfavorite(fav: FavoriteEntity) {
        viewModelScope.launch {
            runCatching { NvFavoriteDirect.remove(db, privacy, fav.sourceId, fav.path) }
        }
    }

    /**
     * 收藏行跳目录/「打开所在文件夹」目标（sharedFavoriteTargetOf 全段口径：kind=FOLDER
     * 跳目录本身、文件跳父目录）。mock 检查同首页 folderTargetOf 口径；null = 无文件夹
     * 概念（LOCAL 源已删/远程直链），调用方隐藏该项/分流判 UNROUTABLE。
     */
    fun favoriteTargetOf(fav: FavoriteEntity): com.novax.app.ui.files.NvFilesDeepLink.Target? =
        if (NvPlaybackLauncher.isMockMediaId(fav.path)) {
            null
        } else {
            sharedFavoriteTargetOf(
                fav.sourceId,
                fav.path,
                fav.kind == FavoriteEntity.KIND_FOLDER,
                cachedSources,
            )
        }

    companion object {
        /** viewModel(factory = ...) 入口（App 无 DI 框架） */
        fun factory(appContext: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FavoritesViewModel(appContext) as T
            }
    }
}
