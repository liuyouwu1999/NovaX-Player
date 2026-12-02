package com.novax.app.ui.favorites

import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收藏封面查找链分级测试（收藏页与NAS文件管理 T7，设计 §5.4；lookup 全注入纯函数直测）：
 * 1 媒体库 JOIN → 2 sizeBytes 旁路缓存（LOCAL 反查：media_items 真帧优先）→ 3 stat 兜底
 * 目标清单（NAS 文件行 + 缺值；首页只消费 1/2 级 = 3 级不进首页管线）。
 */
class NvFavoriteCoverChainTest {

    private fun input(
        sourceId: Long? = 5L,
        path: String = "/nas/电影/a.mkv",
        kind: String = "MOVIE",
        sizeBytes: Long? = 123L,
        joinThumb: String? = null,
    ) = NvFavoriteCoverInput(sourceId, path, kind, sizeBytes, joinThumb)

    // ---------- 1 级：JOIN 命中直用 ----------

    @Test
    fun `一级JOIN命中直用_不查旁路`() = runTest {
        var bypassCalled = false
        val out = resolveFavoriteCover(
            input(joinThumb = "/cache/thumbs/db.jpg"),
            locals = emptyList(),
            mediaItemsLookup = { _, _ -> null },
            bypassLookup = { _, _, _ -> bypassCalled = true; "/bypass.jpg" },
        )
        assertEquals("/cache/thumbs/db.jpg", out)
        assertTrue(!bypassCalled)
    }

    // ---------- 2 级：sizeBytes 旁路（NAS 直查 / LOCAL 反查） ----------

    @Test
    fun `二级NAS行直查旁路_键带sizeBytes`() = runTest {
        var gotPath = ""
        var gotSize = 0L
        val out = resolveFavoriteCover(
            input(sourceId = 5L, path = "/nas/电影/a.mkv", sizeBytes = 123L),
            locals = emptyList(),
            mediaItemsLookup = { _, _ -> null },
            bypassLookup = { _, path, size -> gotPath = path; gotSize = size; "/bypass.jpg" },
        )
        assertEquals("/bypass.jpg", out)
        assertEquals("/nas/电影/a.mkv", gotPath)
        assertEquals(123L, gotSize)
    }

    @Test
    fun `二级缺sizeBytes恒null_零旁路查询`() = runTest {
        var called = false
        val out = resolveFavoriteCover(
            input(sizeBytes = null),
            locals = listOf(7L to "/sdcard/Movies"),
            mediaItemsLookup = { _, _ -> called = true; "/db.jpg" },
            bypassLookup = { _, _, _ -> called = true; "/bypass.jpg" },
        )
        assertEquals(null, out)
        assertTrue(!called)
    }

    @Test
    fun `二级LOCAL反查_媒体库真帧优先于旁路`() = runTest {
        var bypassCalled = false
        var gotRel = ""
        val out = resolveFavoriteCover(
            input(sourceId = null, path = "/sdcard/Movies/剧/a.mkv", sizeBytes = 9L),
            locals = listOf(7L to "/sdcard/Movies"),
            mediaItemsLookup = { sid, rel ->
                assertEquals(7L, sid)
                gotRel = rel
                "/cache/thumbs/db.jpg"
            },
            bypassLookup = { _, _, _ -> bypassCalled = true; "/bypass.jpg" },
        )
        assertEquals("/cache/thumbs/db.jpg", out)
        assertEquals("/剧/a.mkv", gotRel)   // 源根前缀反查出源内相对路径（enrichLocalThumbs 先例）
        assertTrue(!bypassCalled)
    }

    @Test
    fun `二级LOCAL反查_媒体库落空回退旁路`() = runTest {
        val out = resolveFavoriteCover(
            input(sourceId = null, path = "/sdcard/Movies/剧/a.mkv", sizeBytes = 9L),
            locals = listOf(7L to "/sdcard/Movies"),
            mediaItemsLookup = { _, _ -> null },
            bypassLookup = { sid, rel, size ->
                assertEquals(7L, sid); assertEquals("/剧/a.mkv", rel); assertEquals(9L, size)
                "/bypass.jpg"
            },
        )
        assertEquals("/bypass.jpg", out)
    }

    @Test
    fun `二级LOCAL路径不在任何源根下_落空零查询`() = runTest {
        var called = false
        val out = resolveFavoriteCover(
            input(sourceId = null, path = "/storage/emulated/0/Other/a.mkv", sizeBytes = 9L),
            locals = listOf(7L to "/sdcard/Movies"),
            mediaItemsLookup = { _, _ -> called = true; "/db.jpg" },
            bypassLookup = { _, _, _ -> called = true; "/bypass.jpg" },
        )
        assertEquals(null, out)
        assertTrue(!called)
    }

    @Test
    fun `二级文件夹收藏恒占位_即使误带sizeBytes`() = runTest {
        var called = false
        val out = resolveFavoriteCover(
            input(kind = FavoriteEntity.KIND_FOLDER, sizeBytes = 9L),
            locals = emptyList(),
            mediaItemsLookup = { _, _ -> called = true; "/db.jpg" },
            bypassLookup = { _, _, _ -> called = true; "/bypass.jpg" },
        )
        assertEquals(null, out)
        assertTrue(!called)
    }

    // ---------- 3 级：stat 兜底目标清单（仅收藏页接线） ----------

    @Test
    fun `stat目标_仅NAS文件行且缺值`() {
        val targets = statBackfillTargets(
            listOf(
                input(sourceId = 5L, sizeBytes = null),                              // NAS 文件缺值 → 入
                input(sourceId = 5L, sizeBytes = 100L),                              // 已有快照 → 不入
                input(sourceId = null, path = "/sdcard/a.mkv", sizeBytes = null),    // LOCAL 缺值 → 不入（文件页懒自愈）
                input(sourceId = 6L, kind = FavoriteEntity.KIND_FOLDER, sizeBytes = null), // 文件夹 → 不入
            ),
        )
        assertEquals(1, targets.size)
        assertEquals("/nas/电影/a.mkv", targets[0].path)
    }

    @Test
    fun `stat目标_空表与全值表均空`() {
        assertTrue(statBackfillTargets(emptyList()).isEmpty())
        assertTrue(statBackfillTargets(listOf(input(sizeBytes = 1L))).isEmpty())
    }

    // ---------- LOCAL 源根归一 ----------

    @Test
    fun `localRootsOf_只取LOCAL且滤空根_去尾分隔符`() {
        val locals = localRootsOf(
            listOf(
                SourceEntity(id = 1L, type = SourceType.WEBDAV, nickname = "nas", shareOrPath = "/dav"),
                SourceEntity(id = 2L, type = SourceType.LOCAL, nickname = "本机", shareOrPath = "/sdcard/Movies/"),
                SourceEntity(id = 3L, type = SourceType.LOCAL, nickname = "空", shareOrPath = ""),
                SourceEntity(id = 4L, type = SourceType.SMB, nickname = "smb", shareOrPath = "media"),
            ),
        )
        assertEquals(listOf(2L to "/sdcard/Movies"), locals)
    }
}
