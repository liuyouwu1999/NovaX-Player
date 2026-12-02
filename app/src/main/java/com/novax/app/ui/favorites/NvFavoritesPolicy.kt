package com.novax.app.ui.favorites

import androidx.annotation.StringRes
import com.novax.app.R
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.ui.files.NvFilesDeepLink

/**
 * 收藏页策略纯函数层（收藏页与NAS文件管理 T7，设计 §5.4；无 Android 框架依赖，JVM 直测）：
 * 排序比较器（收藏时间/名称 × 升降 + **文件夹恒置顶**）、页内搜索过滤、点击分流判定。
 * 首页收藏 rail 与收藏页共用同一分流判定（[favoriteRouteOf] + [openFavoriteRouted]），
 * 两处 UI 不得各自实现（简报不可缩水项：避免漂移）。
 */

// ---------- 卡片行模型 ----------

/** 收藏页卡片行（隐私过滤 + 封面链解析后的展示形态；[entity] 恒为解密后明文形态） */
data class FavoriteCard(
    val key: String,
    val title: String,
    val isFolder: Boolean,
    val kind: String,
    val thumbPath: String?,           // 封面链 1/2 级解析结果；null → 占位（3 级 stat 只改库不改本行）
    val entity: FavoriteEntity,       // 点击/长按动作源（path/sourceId/sizeBytes/kind）
)

// ---------- 排序 ----------

/** 收藏页排序模式（设计 §5.4：收藏时间/名称 × 升降；文件夹恒置顶，不提供「关闭」） */
enum class NvFavoriteSortMode(@StringRes val labelRes: Int) {
    ADDED_DESC(R.string.fav_sort_added_desc),
    ADDED_ASC(R.string.fav_sort_added_asc),
    NAME_ASC(R.string.fav_sort_name_asc),
    NAME_DESC(R.string.fav_sort_name_desc),
}

/**
 * 排序比较器（纯函数）：**文件夹恒置顶**（isFolder true 恒在 false 前，四种模式一致），
 * 其余按模式键排序；同键保持稳定序（sortedWith 稳定，DB 最近优先次序兜底）。
 * 名称比较 lowercase（与库页/文件页名称排序同口径）。
 */
fun sortFavoriteCards(rows: List<FavoriteCard>, mode: NvFavoriteSortMode): List<FavoriteCard> {
    val byMode = when (mode) {
        NvFavoriteSortMode.ADDED_DESC -> compareByDescending<FavoriteCard> { it.entity.addedAt }
        NvFavoriteSortMode.ADDED_ASC -> compareBy { it.entity.addedAt }
        NvFavoriteSortMode.NAME_ASC -> compareBy { it.title.lowercase() }
        NvFavoriteSortMode.NAME_DESC -> compareByDescending { it.title.lowercase() }
    }
    return rows.sortedWith(compareByDescending<FavoriteCard> { it.isFolder }.then(byMode))
}

// ---------- 搜索 ----------

/**
 * 页内搜索过滤（纯函数）：标题 contains、忽略大小写；空白查询原样全量返回
 * （trim 后空 = 未输入）。只匹配标题——收藏行无路径展示面，不搜路径防隐私密文/深层
 * 目录名泄露到搜索建议。
 */
fun filterFavoriteCards(rows: List<FavoriteCard>, query: String): List<FavoriteCard> {
    val q = query.trim()
    if (q.isEmpty()) return rows
    return rows.filter { it.title.contains(q, ignoreCase = true) }
}

// ---------- 点击分流判定 ----------

/** 收藏行点击分流结果（首页 rail 与收藏页同一枚举，判定与执行分离便于直测） */
enum class NvFavoriteRoute {
    /** 目录收藏 → NvFilesDeepLink 跳文件页对应目录（breadcrumb 全段） */
    FOLDER,

    /** 文件收藏 → 直接尝试播放（不要求媒体库有行；NAS 行不做点击期可达性检查=零网络） */
    PLAY_FILE,

    /** LOCAL 文件行磁盘缺失（零网络 stat 实证）→ toast 可行动文案，不删收藏 */
    DEAD_LOCAL_FILE,

    /** 遗留 mock 收藏（mock 已退役）→ 忽略（与旧 openRealFavorite 口径一致） */
    MOCK,

    /** 目录收藏但目标不可推导（LOCAL 源已删/远程直链）→ toast 同文案 */
    UNROUTABLE,
}

/**
 * 点击分流判定（纯函数，设计 §5.4「收藏页与首页收藏 rail 同一分流」）：
 * - mock mediaId（isMockMediaId）且**无路径分隔符** → MOCK 忽略。mock id（"m1"）的结构
 *   特征 = 无任何路径分隔符的短 token；Windows 桌面绝对路径（C:\…）过不了 isMockMediaId
 *   的「/ 开头」约定，用分隔符条件区分——本纯函数须在 Windows 开发机 JVM 直测。生产无
 *   感知差异（LOCAL 收藏恒绝对路径，mock id 恒无分隔符）；
 * - kind=FOLDER：folderTarget 可推导 → FOLDER，否则 UNROUTABLE；
 * - 文件：LOCAL 行（sourceId=null）做零网络磁盘存活检查（File.isFile 一次 stat；含
 *   "://" 的远程直链跳过 stat 恒 PLAY_FILE，防对 URL 做无意义磁盘查询）——缺失 →
 *   DEAD_LOCAL_FILE（报错不删收藏，废除旧「死收藏自动清理」的删除分支）；
 *   NAS 行不做任何点击期检查（stat 需网络，首页红线）恒 PLAY_FILE，播放失败由播放器
 *   错误层呈现。
 * [folderTarget] 由调用方经 ui.files.favoriteTargetOf 推导（本层不反向依赖解析实现）。
 */
fun favoriteRouteOf(fav: FavoriteEntity, folderTarget: NvFilesDeepLink.Target?): NvFavoriteRoute = when {
    com.novax.app.ui.home.NvPlaybackLauncher.isMockMediaId(fav.path) &&
        !fav.path.contains("/") && !fav.path.contains("\\") -> NvFavoriteRoute.MOCK
    fav.kind == FavoriteEntity.KIND_FOLDER ->
        if (folderTarget != null) NvFavoriteRoute.FOLDER else NvFavoriteRoute.UNROUTABLE
    fav.sourceId == null && !fav.path.contains("://") && !java.io.File(fav.path).isFile ->
        NvFavoriteRoute.DEAD_LOCAL_FILE
    else -> NvFavoriteRoute.PLAY_FILE
}
