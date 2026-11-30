package com.novax.app.data.smb

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.fileops.NvWriteErrors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T2 SMB 写方法纯面单测（2026-11-30 设计 §5.1）：
 * - 源级写门控（gatedWrite → NvFileOpsPolicy.isWritableSmbPath）：未选共享整源禁写、
 *   /@share 虚拟前缀（含裸前缀）fail-closed——建连之前拒绝；
 * - mkdir 同名双查谓词（fileExists 只认文件，须 folderExists 并查）；
 * - cause 链保留契约：连接失败（loopback 拒连，无外部网络）时原始传输异常在 cause 链上
 *   可走查（上层结构化分类的前提）。
 *
 * 未测挂账（wire 级行为，无 fake DiskShare 先例，T8 冒烟 Dav 风格真机/模拟器补）：
 * DiskEntry.rename(replaceIfExists=false) 的服务器端同名碰撞（STATUS_OBJECT_NAME_COLLISION）、
 * AccessMask.DELETE 句柄上的 rename 实际、rmdir(deleteChildren=true) 递归删、
 * fileExists/folderExists 双查的真实往返。
 */
class SmbClientWriteTest {

    private val client = SmbClient()

    /** 配了共享的正常源（host 指向 loopback 拒连端口：门控通过后的真实失败路径可复现） */
    private fun configuredSource(port: Int = 1) = SourceEntity(
        type = SourceType.SMB, nickname = "nas", host = "127.0.0.1", port = port,
        username = "u", password = "plain", shareOrPath = "media",
    )

    /** 未选共享源（虚拟根共享枚举形态） */
    private fun unconfiguredSource() = SourceEntity(
        type = SourceType.SMB, nickname = "nas", host = "127.0.0.1", port = 1,
        username = "u", password = "plain", shareOrPath = "",
    )

    private fun chainHas(t: Throwable?, match: (Throwable) -> Boolean): Boolean =
        generateSequence(t) { it.cause }.take(10).any(match)

    /** 与 SmbClient.isTransportError 同口径的「原始传输异常可达」判定 */
    private fun hasTransportCause(t: Throwable?): Boolean = chainHas(t) {
        it is java.net.ConnectException ||
            it is java.net.SocketException ||
            it is java.io.EOFException ||
            it.javaClass.simpleName.contains("TransportException") ||
            it.javaClass.simpleName.contains("ConnectionException")
    }

    // ---------- 源级门控（fail-closed，无网络） ----------

    @Test
    fun writeGating_blankShare_rejectedWithoutCodes() = runBlocking {
        val ops = listOf<suspend () -> Result<Unit>>(
            { client.rename(unconfiguredSource(), "/a.mkv", "/b.mkv") },
            { client.delete(unconfiguredSource(), "/a.mkv", isDir = false) },
            { client.mkdir(unconfiguredSource(), "/newdir") },
        )
        for (op in ops) {
            val result = op()
            assertTrue(result.isFailure)
            // 门控拒绝无协议状态码可携带（GENERIC 形态），绝无同名误标
            val s = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
            assertTrue(s.smbStatus == null && s.sftpStatus == null && s.httpCode == null)
            assertFalse(s.nameCollision)
            assertFalse(hasTransportCause(result.exceptionOrNull()))   // 建连之前拒绝
        }
    }

    @Test
    fun writeGating_virtualPrefixPaths_rejected() = runBlocking {
        // 配置了共享的源拿 /@share 虚拟路径（含裸前缀）写盘 → 字面 "@share" 目录风险，拒绝
        for (path in listOf("/@share/Movies/a.mkv", "/@share", "/@share/")) {
            val result = client.rename(configuredSource(), path, "/ok.mkv")
            assertTrue("path=$path", result.isFailure)
            assertFalse("path=$path", hasTransportCause(result.exceptionOrNull()))
        }

    }

    // ---------- cause 链保留（门控通过 → 建连失败路径，loopback 拒连零外部网络） ----------

    @Test
    fun rename_connectFailure_originalTransportExceptionPreservedInCauseChain() = runBlocking {
        val result = client.rename(configuredSource(), "/a.mkv", "/b.mkv")
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()!!
        assertTrue("原始传输异常必须在 cause 链上可走查", hasTransportCause(ex))
        // 无协议状态码被伪造（分类只能依赖真实服务器异常）
        val s = NvWriteErrors.structuredOf(ex)
        assertTrue(s.smbStatus == null && s.sftpStatus == null && s.httpCode == null)

    }

    @Test
    fun delete_connectFailure_resultIsFailureWithCause() = runBlocking {
        val result = client.delete(configuredSource(), "/a.mkv", isDir = false)
        assertTrue(result.isFailure)
        assertTrue(hasTransportCause(result.exceptionOrNull()))

    }

    @Test
    fun mkdir_connectFailure_resultIsFailureWithCause() = runBlocking {
        val result = client.mkdir(configuredSource(), "/newdir")
        assertTrue(result.isFailure)
        assertTrue(hasTransportCause(result.exceptionOrNull()))

    }

    // ---------- mkdir 同名双查谓词（纯函数） ----------

    @Test
    fun mkdirNameTaken_fileExistsOnly_countsAsTaken() {
        // fileExists 只认文件：单查它会放过同名目录——双查语义锚定
        assertTrue(smbMkdirNameTaken(fileExists = true, folderExists = false))
    }

    @Test
    fun mkdirNameTaken_folderExistsOnly_countsAsTaken() {
        assertTrue(smbMkdirNameTaken(fileExists = false, folderExists = true))
    }

    @Test
    fun mkdirNameTaken_bothFree_and_bothTaken() {
        assertFalse(smbMkdirNameTaken(fileExists = false, folderExists = false))
        assertTrue(smbMkdirNameTaken(fileExists = true, folderExists = true))
    }
}
