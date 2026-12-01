package com.novax.app.data

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.fileops.NvWriteErrors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * T2 门面写操作路由单测（2026-11-30 设计 §5.1）：LOCAL 分支用临时目录真实 java.io.File
 * 全测（同名拒绝/跨目录移动/递归删/新建）；JELLYFIN 防御性拒绝；SMB 源级禁写门控路由可达
 * （未选共享/虚拟前缀在建连前拒绝，loopback 零外部网络）。
 */
class NvSourceRepositoryFileOpsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val repo = NvSourceRepository()

    /** LOCAL 源：根 = 临时目录（browse path "/" 开头相对根，与 list 同口径） */
    private fun localSource(): SourceEntity = SourceEntity(
        type = SourceType.LOCAL, nickname = "local", shareOrPath = tmp.root.absolutePath,
    )

    private fun jellyfinSource() = SourceEntity(
        type = SourceType.JELLYFIN, nickname = "jf", host = "127.0.0.1", port = 8096,
    )

    private fun smbSource(shareOrPath: String) = SourceEntity(
        type = SourceType.SMB, nickname = "nas", host = "127.0.0.1", port = 1,
        username = "u", password = "plain", shareOrPath = shareOrPath,
    )

    private fun fileOf(path: String): File = File(tmp.root, path.trimStart('/'))

    private fun writeFile(path: String, content: String = "data"): File =
        fileOf(path).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    // ---------- rename（同目录改名） ----------

    @Test
    fun renameLocal_sameDir_fileRenamed() = runBlocking {
        writeFile("a.txt", "hello")
        val result = repo.rename(localSource(), "/a.txt", "/b.txt")
        assertTrue(result.isSuccess)
        assertTrue(fileOf("b.txt").isFile)
        assertEquals("hello", fileOf("b.txt").readText())
        assertFalse(fileOf("a.txt").exists())
    }

    @Test
    fun renameLocal_targetExists_refusesWithCollisionMark_sourceIntact() = runBlocking {
        writeFile("a.txt", "src")
        writeFile("b.txt", "dst")
        val result = repo.rename(localSource(), "/a.txt", "/b.txt")
        assertTrue(result.isFailure)
        // 同名拒绝红线：dst.exists() 预检 → NvNameCollisionException（cause 链标记），绝不覆盖
        assertTrue(NvWriteErrors.hasNameCollision(result.exceptionOrNull()!!))
        assertEquals("src", fileOf("a.txt").readText())
        assertEquals("dst", fileOf("b.txt").readText())
    }

    @Test
    fun renameLocal_crossDirectory_isMove() = runBlocking {
        writeFile("a.txt")
        tmp.newFolder("sub")
        val result = repo.rename(localSource(), "/a.txt", "/sub/a.txt")
        assertTrue(result.isSuccess)
        assertTrue(fileOf("sub/a.txt").isFile)
        assertFalse(fileOf("a.txt").exists())
    }

    // ---------- delete ----------

    @Test
    fun deleteLocal_file_removed() = runBlocking {
        writeFile("a.txt")
        val result = repo.delete(localSource(), "/a.txt", isDir = false)
        assertTrue(result.isSuccess)
        assertFalse(fileOf("a.txt").exists())
    }

    @Test
    fun deleteLocal_dir_recursive_wholeTreeGone() = runBlocking {
        writeFile("dir/nested/deep/v.mkv")
        writeFile("dir/b.txt")
        val result = repo.delete(localSource(), "/dir/", isDir = true)
        assertTrue(result.isSuccess)
        assertFalse(fileOf("dir").exists())
    }

    @Test
    fun deleteLocal_missingFile_fails() = runBlocking {
        val result = repo.delete(localSource(), "/ghost.txt", isDir = false)
        assertTrue(result.isFailure)
        assertFalse(NvWriteErrors.hasNameCollision(result.exceptionOrNull()!!))
    }

    // ---------- mkdir ----------

    @Test
    fun mkdirLocal_newDir_created() = runBlocking {
        val result = repo.mkdir(localSource(), "/newdir")
        assertTrue(result.isSuccess)
        assertTrue(fileOf("newdir").isDirectory)
    }

    @Test
    fun mkdirLocal_targetExists_refusesWithCollisionMark() = runBlocking {
        tmp.newFolder("taken")
        val result = repo.mkdir(localSource(), "/taken")
        assertTrue(result.isFailure)
        assertTrue(NvWriteErrors.hasNameCollision(result.exceptionOrNull()!!))
        assertTrue(fileOf("taken").isDirectory)
    }

    @Test
    fun mkdirLocal_missingParent_failsWithoutCollisionMark() = runBlocking {
        val result = repo.mkdir(localSource(), "/no-such-parent/child")
        assertTrue(result.isFailure)
        assertFalse(NvWriteErrors.hasNameCollision(result.exceptionOrNull()!!))
    }

    // ---------- SFTP 预检命中短路（T4 复审 P2-2 锚：SftpClient final 无 fake 面，分支抽纯函数锚定） ----------

    @Test
    fun sftpPrecheck_targetExists_returnsCollisionFailure() {
        val r = repo.sftpRenameCollision(targetExists = true)!!
        assertTrue("命中必须短路为失败结果", r.isFailure)
        assertTrue("同名标记随结果携带（VM 直映同名文案）", NvWriteErrors.hasNameCollision(r.exceptionOrNull()!!))
    }

    @Test
    fun sftpPrecheck_targetAbsent_null_continuesToBareRename() {
        assertEquals("未命中放行走裸 rename（服务器端硬保障拒覆盖）", null, repo.sftpRenameCollision(targetExists = false))
    }

    // ---------- move（语义糖：目标推导 + 防环 + rename） ----------

    @Test
    fun move_fileIntoSiblingDir_landsAsDirPlusFileName() = runBlocking {
        writeFile("a.txt")
        tmp.newFolder("sub")
        val result = repo.move(localSource(), "/a.txt", "/sub")
        assertTrue(result.isSuccess)
        assertTrue(fileOf("sub/a.txt").isFile)
        assertFalse(fileOf("a.txt").exists())
    }

    @Test
    fun move_dirEntry_trailingSlashSource_keepsName() = runBlocking {
        tmp.newFolder("dir1")
        tmp.newFolder("sub")
        val result = repo.move(localSource(), "/dir1/", "/sub")
        assertTrue(result.isSuccess)
        assertTrue(fileOf("sub/dir1").isDirectory)
        assertFalse(fileOf("dir1").exists())
    }

    @Test
    fun move_intoOwnSubtree_rejectedBeforeAnyFsChange() = runBlocking {
        tmp.newFolder("dir1")
        writeFile("dir1/keep.txt")
        val result = repo.move(localSource(), "/dir1", "/dir1/inner")
        assertTrue(result.isFailure)
        assertTrue(fileOf("dir1/keep.txt").isFile)   // 文件系统零变化
        val s = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
        assertTrue(s.smbStatus == null && s.sftpStatus == null && s.httpCode == null)
        assertFalse(s.nameCollision)
    }

    // ---------- JELLYFIN：防御性拒绝（无协议码、无同名标记） ----------

    @Test
    fun jellyfin_allWriteOps_rejectedDefensively() = runBlocking {
        for (op in listOf<suspend () -> Result<Unit>>(
            { repo.rename(jellyfinSource(), "/a", "/b") },
            { repo.delete(jellyfinSource(), "/a", isDir = false) },
            { repo.move(jellyfinSource(), "/a", "/sub") },
            { repo.mkdir(jellyfinSource(), "/newdir") },
        )) {
            val result = op()
            assertTrue(result.isFailure)
            val s = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
            assertTrue(s.smbStatus == null && s.sftpStatus == null && s.httpCode == null)
            assertFalse(s.nameCollision)
        }
    }

    // ---------- SMB 路由可达源级门控（未选共享/虚拟前缀，建连前拒绝，无网络） ----------

    @Test
    fun smbRouting_unconfiguredShareAndVirtualPaths_gatedBeforeConnect() = runBlocking {
        for (op in listOf<suspend () -> Result<Unit>>(
            { repo.rename(smbSource(""), "/a.mkv", "/b.mkv") },
            { repo.delete(smbSource(""), "/a.mkv", isDir = false) },
            { repo.mkdir(smbSource(""), "/newdir") },
            { repo.rename(smbSource("media"), "/@share/Movies/a.mkv", "/b.mkv") },
            { repo.rename(smbSource("media"), "/a.mkv", "/@share") },
        )) {
            val result = op()
            assertTrue(result.isFailure)
            val s = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
            assertTrue(s.smbStatus == null && s.sftpStatus == null && s.httpCode == null)
            assertFalse(s.nameCollision)
        }
    }
}
