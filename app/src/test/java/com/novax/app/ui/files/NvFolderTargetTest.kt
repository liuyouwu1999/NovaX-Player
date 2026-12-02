package com.novax.app.ui.files

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 「打开所在文件夹」目标推导纯函数测试（2026-10-13，逻辑即 WatchHistoryViewModel 原实现口径） */
class NvFolderTargetTest {

    /** id=2 与 id=3 前缀重叠：钉死「firstOrNull 首个匹配」现状语义 */
    private val sources = listOf(
        SourceEntity(id = 1L, type = SourceType.SMB, nickname = "NAS", shareOrPath = "smb://nas/media"),
        SourceEntity(id = 2L, type = SourceType.LOCAL, nickname = "本机", shareOrPath = "/sdcard/Movies"),
        SourceEntity(id = 3L, type = SourceType.LOCAL, nickname = "下载", shareOrPath = "/sdcard/Movies/Downloads"),
    )

    @Test fun `有源直达_面包屑去文件名`() {
        val t = folderTargetOf(1L, "电影/合集/a.mkv", sources)!!
        assertEquals(1L, t.sourceId)
        assertEquals(listOf("电影", "合集"), t.breadcrumb)
    }

    @Test fun `有源_根目录文件_空面包屑`() {
        val t = folderTargetOf(1L, "a.mkv", sources)!!
        assertEquals(1L, t.sourceId)
        assertEquals(emptyList<String>(), t.breadcrumb)
    }

    @Test fun `本地直连绝对路径回配LOCAL源`() {
        val t = folderTargetOf(null, "/sdcard/Movies/合集/a.mkv", sources)!!
        assertEquals(2L, t.sourceId)
        assertEquals(listOf("合集"), t.breadcrumb)
    }

    @Test fun `多LOCAL源前缀重叠取首个匹配`() {
        val t = folderTargetOf(null, "/sdcard/Movies/Downloads/x.mp4", sources)!!
        assertEquals(2L, t.sourceId)
        assertEquals(listOf("Downloads"), t.breadcrumb)
    }

    @Test fun `绝对路径无匹配源返回null`() {
        assertNull(folderTargetOf(null, "/storage/emulated/0/Video/a.mkv", sources))
    }

    @Test fun `远程直链URL返回null`() {
        assertNull(folderTargetOf(null, "https://example.com/a.mkv", sources))
    }

    @Test fun `breadcrumb口径_重复斜杠与文件名`() {
        assertEquals(listOf("a", "b"), breadcrumbOf("a//b/c.mkv"))
        assertEquals(emptyList<String>(), breadcrumbOf("/a.mkv"))
    }

    @Test fun `folder面包屑全段_目录本身即目标不丢末段`() {
        // 2026-11-30 文件夹收藏跳转（设计 §5.4）：breadcrumbOf 的 dropLast 是给文件找父目录的，
        // folder variant 不丢末段——否则文件夹收藏跳转会落在父目录
        assertEquals(listOf("电影", "合集"), folderBreadcrumbOf("/电影/合集"))
        assertEquals(listOf("电影", "合集"), folderBreadcrumbOf("/电影/合集/"))
        assertEquals(listOf("a"), folderBreadcrumbOf("/a"))
        assertEquals(emptyList<String>(), folderBreadcrumbOf("/"))
        assertEquals(listOf("a", "b"), folderBreadcrumbOf("a//b/"))
    }

    @Test fun `file面包屑回归护栏_仍维持dropLast`() {
        // file variant 回归护栏：folder variant 落地不得改变文件找父目录的既有口径
        assertEquals(listOf("电影", "合集"), breadcrumbOf("/电影/合集/a.mkv"))
        assertEquals(emptyList<String>(), breadcrumbOf("/a.mkv"))
        assertEquals(emptyList<String>(), breadcrumbOf("/"))
    }

    // ---------- favoriteTargetOf（收藏页与NAS文件管理 T7，设计 §5.4） ----------

    @Test fun `收藏行_文件夹跳目录本身_全段不丢末段`() {
        // 设计 §5.4：kind=FOLDER 用 folderBreadcrumbOf 全段——folderTargetOf 的 dropLast
        // 会把文件夹收藏跳到其父目录
        val t = favoriteTargetOf(1L, "电影/合集", isFolder = true, sources = sources)!!
        assertEquals(1L, t.sourceId)
        assertEquals(listOf("电影", "合集"), t.breadcrumb)
    }

    @Test fun `收藏行_文件跳父目录_与folderTargetOf一致`() {
        val t = favoriteTargetOf(1L, "电影/合集/a.mkv", isFolder = false, sources = sources)!!
        assertEquals(1L, t.sourceId)
        assertEquals(listOf("电影", "合集"), t.breadcrumb)
        // 与既有 folderTargetOf 逐值同口径（同一实现的 isFolder=false 委托）
        assertEquals(folderTargetOf(1L, "电影/合集/a.mkv", sources), t)
    }

    @Test fun `收藏行_LOCAL文件夹_根前缀反查加全段`() {
        val t = favoriteTargetOf(null, "/sdcard/Movies/合集", isFolder = true, sources = sources)!!
        assertEquals(2L, t.sourceId)
        assertEquals(listOf("合集"), t.breadcrumb)
    }

    @Test fun `收藏行_LOCAL文件夹恰为源根_空面包屑`() {
        val t = favoriteTargetOf(null, "/sdcard/Movies", isFolder = true, sources = sources)!!
        assertEquals(2L, t.sourceId)
        assertEquals(emptyList<String>(), t.breadcrumb)
    }

    @Test fun `收藏行_LOCAL文件无匹配源返回null`() {
        assertNull(favoriteTargetOf(null, "/storage/emulated/0/Video/a.mkv", isFolder = false, sources = sources))
    }

    @Test fun `收藏行_远程直链返回null`() {
        assertNull(favoriteTargetOf(null, "https://example.com/a.mkv", isFolder = true, sources = sources))
    }
}
