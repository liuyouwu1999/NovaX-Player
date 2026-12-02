package com.novax.app.ui.favorites

import com.novax.app.data.db.FavoriteEntity
import com.novax.app.ui.files.NvFilesDeepLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 收藏页策略纯函数测试（收藏页与NAS文件管理 T7，设计 §5.4）：
 * 排序比较器（收藏时间/名称 × 升降 + 文件夹恒置顶全组合）、页内搜索过滤、
 * 点击分流判定（FOLDER/文件/LOCAL 失效/mock/不可路由）。
 */
class NvFavoritesPolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun card(
        title: String,
        addedAt: Long,
        isFolder: Boolean = false,
        path: String = "/nas/$title",
        sourceId: Long? = 5L,
        kind: String = if (isFolder) FavoriteEntity.KIND_FOLDER else "MOVIE",
        sizeBytes: Long? = 1000L,
    ): FavoriteCard = FavoriteCard(
        key = favoriteKeyOf(sourceId, path),
        title = title,
        isFolder = isFolder,
        kind = kind,
        thumbPath = null,
        entity = FavoriteEntity(
            sourceId = sourceId, path = path, title = title, kind = kind,
            addedAt = addedAt, sizeBytes = sizeBytes,
        ),
    )

    // ---------- 排序：文件夹恒置顶 × 四模式 ----------

    @Test
    fun `排序_默认收藏时间降序_文件夹恒置顶`() {
        val rows = listOf(
            card("b.mkv", addedAt = 2L),
            card("合集", addedAt = 1L, isFolder = true),
            card("a.mkv", addedAt = 3L),
        )
        val out = sortFavoriteCards(rows, NvFavoriteSortMode.ADDED_DESC)
        assertEquals(listOf("合集", "a.mkv", "b.mkv"), out.map { it.title })
    }

    @Test
    fun `排序_时间升序_文件夹仍置顶`() {
        val rows = listOf(
            card("late.mkv", addedAt = 30L),
            card("合集", addedAt = 20L, isFolder = true),
            card("early.mkv", addedAt = 10L),
        )
        val out = sortFavoriteCards(rows, NvFavoriteSortMode.ADDED_ASC)
        assertEquals(listOf("合集", "early.mkv", "late.mkv"), out.map { it.title })
    }

    @Test
    fun `排序_名称升降序_大小写不敏感_文件夹仍置顶`() {
        val rows = listOf(
            card("banana.mkv", addedAt = 1L),
            card("Apple.mkv", addedAt = 2L),
            card("文件夹", addedAt = 3L, isFolder = true),
        )
        assertEquals(
            listOf("文件夹", "Apple.mkv", "banana.mkv"),
            sortFavoriteCards(rows, NvFavoriteSortMode.NAME_ASC).map { it.title },
        )
        assertEquals(
            listOf("文件夹", "banana.mkv", "Apple.mkv"),
            sortFavoriteCards(rows, NvFavoriteSortMode.NAME_DESC).map { it.title },
        )
    }

    @Test
    fun `排序_纯文件夹集合不炸_空集合不炸`() {
        assertEquals(1, sortFavoriteCards(listOf(card("d", 1L, isFolder = true)), NvFavoriteSortMode.NAME_ASC).size)
        assertEquals(0, sortFavoriteCards(emptyList(), NvFavoriteSortMode.ADDED_DESC).size)
    }

    @Test
    fun `排序_同键稳定保持输入序`() {
        val rows = listOf(card("x", addedAt = 5L), card("y", addedAt = 5L))
        assertEquals(listOf("x", "y"), sortFavoriteCards(rows, NvFavoriteSortMode.ADDED_DESC).map { it.title })
    }

    // ---------- 搜索 ----------

    @Test
    fun `搜索_空白查询原样全量返回`() {
        val rows = listOf(card("a", 1L), card("b", 2L))
        assertEquals(rows, filterFavoriteCards(rows, ""))
        assertEquals(rows, filterFavoriteCards(rows, "   "))
    }

    @Test
    fun `搜索_标题contains忽略大小写`() {
        val rows = listOf(card("Alpha.mkv", 1L), card("beta.mkv", 2L), card("伽马", 3L))
        assertEquals(listOf("Alpha.mkv"), filterFavoriteCards(rows, "ALP").map { it.title })
        assertEquals(listOf("beta.mkv"), filterFavoriteCards(rows, "beta").map { it.title })
        assertEquals(listOf("伽马"), filterFavoriteCards(rows, "伽").map { it.title })
        assertTrue(filterFavoriteCards(rows, "不存在").isEmpty())
    }

    @Test
    fun `搜索_查询先trim`() {
        val rows = listOf(card("Alpha.mkv", 1L))
        assertEquals(listOf("Alpha.mkv"), filterFavoriteCards(rows, "  alpha  ").map { it.title })
    }

    // ---------- 点击分流判定 ----------

    @Test
    fun `分流_文件夹有目标跳目录`() {
        val fav = FavoriteEntity(sourceId = 5L, path = "/nas/电影/合集", title = "合集", kind = FavoriteEntity.KIND_FOLDER, addedAt = 1L)
        assertEquals(
            NvFavoriteRoute.FOLDER,
            favoriteRouteOf(fav, NvFilesDeepLink.Target(5L, listOf("电影", "合集"))),
        )
    }

    @Test
    fun `分流_文件夹无目标不可路由`() {
        val fav = FavoriteEntity(sourceId = null, path = "/sdcard/合集", title = "合集", kind = FavoriteEntity.KIND_FOLDER, addedAt = 1L)
        assertEquals(NvFavoriteRoute.UNROUTABLE, favoriteRouteOf(fav, null))
    }

    @Test
    fun `分流_NAS文件恒直播_零点击期检查`() {
        val fav = FavoriteEntity(sourceId = 5L, path = "/nas/电影/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L)
        assertEquals(NvFavoriteRoute.PLAY_FILE, favoriteRouteOf(fav, NvFilesDeepLink.Target(5L, listOf("电影"))))
        // NAS 文件即使 folderTarget 为 null（长按菜单隐藏）也不影响点击分流：文件不跳目录
        assertEquals(NvFavoriteRoute.PLAY_FILE, favoriteRouteOf(fav, null))
    }

    @Test
    fun `分流_LOCAL文件在盘直播`() {
        val f = tmp.newFile("exists.mkv")
        val fav = FavoriteEntity(sourceId = null, path = f.absolutePath, title = "exists", kind = "MOVIE", addedAt = 1L)
        assertEquals(NvFavoriteRoute.PLAY_FILE, favoriteRouteOf(fav, null))
    }

    @Test
    fun `分流_LOCAL文件缺盘报错不删`() {
        // 废除死收藏自动清理的行为锚输入面：LOCAL 行磁盘缺失 → DEAD_LOCAL_FILE（执行层 toast 不删）
        val fav = FavoriteEntity(sourceId = null, path = tmp.root.absolutePath + "/missing.mkv", title = "m", kind = "MOVIE", addedAt = 1L)
        assertEquals(NvFavoriteRoute.DEAD_LOCAL_FILE, favoriteRouteOf(fav, null))
    }

    @Test
    fun `分流_遗留mock收藏忽略`() {
        val fav = FavoriteEntity(sourceId = null, path = "m1", title = "样片", kind = "MOVIE", addedAt = 1L)
        assertEquals(NvFavoriteRoute.MOCK, favoriteRouteOf(fav, null))
    }

    @Test
    fun `分流_远程直链文件直播`() {
        val fav = FavoriteEntity(sourceId = null, path = "https://example.com/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L)
        assertEquals(NvFavoriteRoute.PLAY_FILE, favoriteRouteOf(fav, null))
    }

    // ---------- misc ----------

    @Test
    fun `favoriteKeyOf_键形态与首页favoriteKey同口径`() {
        assertEquals("n:/abs/a.mkv", favoriteKeyOf(null, "/abs/a.mkv"))
        assertEquals("5:/nas/a.mkv", favoriteKeyOf(5L, "/nas/a.mkv"))
    }
}

/** 测试局部键构造（与 HomeDataMapping.favoriteKey 同式；避免 ui.home 反向依赖测试） */
private fun favoriteKeyOf(sourceId: Long?, path: String): String = "${sourceId ?: "n"}:$path"
