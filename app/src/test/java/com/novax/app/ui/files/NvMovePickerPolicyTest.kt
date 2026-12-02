package com.novax.app.ui.files

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收藏页与NAS文件管理 T5 纯函数锚（JVM，零 Android 依赖）：
 * - [NvWriteAccess.isWritable]：写入口单点收口（SMB 虚拟根/未选共享整源禁写、Jellyfin 隐藏、
 *   WebDAV/SFTP/LOCAL 放开）；
 * - [NvMoveTargetPolicy.blockReason]：「移动到…」落点判定（防环优先、SMB 跨共享拒绝）；
 * - [nvBreadcrumbOfDirPath]：目录路径 ↔ 选择器面包屑换算（含 SMB /@share 虚拟前缀）。
 */
class NvMovePickerPolicyTest {

    private fun source(type: SourceType, shareOrPath: String = ""): NvSource = NvSource(
        entity = SourceEntity(type = type, nickname = "n", shareOrPath = shareOrPath),
        name = "n",
        protocol = when (type) {
            SourceType.SMB -> NvProtocol.SMB
            SourceType.WEBDAV -> NvProtocol.WebDav
            SourceType.SFTP -> NvProtocol.SFTP
            SourceType.LOCAL -> NvProtocol.Local
            SourceType.JELLYFIN -> NvProtocol.Jellyfin
        },
        address = "",
        state = NvSourceState.Connected,
    )

    private fun entry(path: String, isDir: Boolean = true) =
        NvFileEntry(name = path.trimEnd('/').substringAfterLast('/'), path = path, isDir = isDir)

    // ---------- 写入口单点收口 ----------

    @Test
    fun `可写判定_四种文件协议放开_jellyfin隐藏`() {
        assertTrue(NvWriteAccess.isWritable(source(SourceType.SMB, "media"), "/a"))
        assertTrue(NvWriteAccess.isWritable(source(SourceType.WEBDAV, "/dav"), "/a"))
        assertTrue(NvWriteAccess.isWritable(source(SourceType.SFTP, "/home/nas"), "/a"))
        assertTrue(NvWriteAccess.isWritable(source(SourceType.LOCAL, "/storage/emulated/0"), "/a"))
        assertFalse(NvWriteAccess.isWritable(source(SourceType.JELLYFIN, "user-id"), "/a"))
        assertFalse(NvWriteAccess.isWritable(null, "/a"))
    }

    @Test
    fun `可写判定_smb未选共享与虚拟前缀整源禁写`() {
        // 未选共享（虚拟根共享枚举）：整源禁写（与 T2 协议层门控同源）
        assertFalse(NvWriteAccess.isWritable(source(SourceType.SMB, ""), "/@share/media/"))
        // 裸虚拟根前缀 /@share 亦禁写（T1 fail-closed 加固）
        assertFalse(NvWriteAccess.isWritable(source(SourceType.SMB, "media"), "/@share"))
        // 已选共享内路径：放行（根 "/" 与普通条目路径）
        assertTrue(NvWriteAccess.isWritable(source(SourceType.SMB, "media"), "/"))
        assertTrue(NvWriteAccess.isWritable(source(SourceType.SMB, "media"), "/videos/a.mkv"))
    }

    // ---------- 「移动到…」落点判定 ----------

    @Test
    fun `落点判定_防环_自身与子树拒绝_无关目录放行`() {
        val dir = entry("/series/")
        assertEquals(
            NvMoveBlockReason.INTO_SELF,
            NvMoveTargetPolicy.blockReason(NvProtocol.Local, null, listOf(dir), "/series"),
        )
        assertEquals(
            NvMoveBlockReason.INTO_SELF,
            NvMoveTargetPolicy.blockReason(NvProtocol.Local, null, listOf(dir), "/series/season1/"),
        )
        // 移入父目录（文件视角）不判环：同名拒绝由协议层兜底
        assertNull(
            NvMoveTargetPolicy.blockReason(NvProtocol.Local, null, listOf(entry("/a/b.mkv", isDir = false)), "/a"),
        )
        assertNull(NvMoveTargetPolicy.blockReason(NvProtocol.Local, null, listOf(dir), "/other/"))
    }

    @Test
    fun `落点判定_批量任一条目命中即禁`() {
        val entries = listOf(entry("/a/movie.mkv", isDir = false), entry("/b/"))
        assertEquals(
            NvMoveBlockReason.INTO_SELF,
            NvMoveTargetPolicy.blockReason(NvProtocol.WebDav, null, entries, "/b/sub/"),
        )
        assertNull(NvMoveTargetPolicy.blockReason(NvProtocol.WebDav, null, entries, "/c/"))
    }

    @Test
    fun `落点判定_smb跨共享拒绝_同共享忽略大小写放行`() {
        val entries = listOf(entry("/videos/a.mkv", isDir = false))
        // 目标带 /@share/other/ 虚拟前缀 → 跨共享
        assertEquals(
            NvMoveBlockReason.CROSS_SHARE,
            NvMoveTargetPolicy.blockReason(NvProtocol.SMB, "media", entries, "/@share/other/videos/"),
        )
        // 共享名 ignoreCase（Windows/Samba 惯例）
        assertNull(
            NvMoveTargetPolicy.blockReason(NvProtocol.SMB, "media", entries, "/@share/MEDIA/videos/"),
        )
        // 已选共享源的普通共享内路径恒同共享
        assertNull(NvMoveTargetPolicy.blockReason(NvProtocol.SMB, "media", entries, "/other/"))
        // 非 SMB 协议不做同共享判定
        assertNull(NvMoveTargetPolicy.blockReason(NvProtocol.WebDav, null, entries, "/whatever/"))
    }

    // ---------- 路径 → 面包屑 ----------

    @Test
    fun `目录路径换算面包屑_根与虚拟前缀`() {
        assertEquals(emptyList<String>(), nvBreadcrumbOfDirPath(""))
        assertEquals(emptyList<String>(), nvBreadcrumbOfDirPath("/"))
        assertEquals(listOf("a", "b"), nvBreadcrumbOfDirPath("/a/b/"))
        assertEquals(listOf("@share", "media", "videos"), nvBreadcrumbOfDirPath("/@share/media/videos/"))
    }
}
