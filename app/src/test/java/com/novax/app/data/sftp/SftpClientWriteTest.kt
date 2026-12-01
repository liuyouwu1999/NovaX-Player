package com.novax.app.data.sftp

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.fileops.NvWriteErrors
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.sftp.FileMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * T2 SFTP 写方法纯面单测（2026-11-30 设计 §5.1）：
 * - [deletePlanOf] 纯函数：**SYMLINK 一律 unlink 绝不下钻**（防环/防误删链外内容红线锚点）、
 *   DIRECTORY 下钻、其余 rm；
 * - cause 链保留契约：连接失败（loopback 拒连）时原始传输异常在 cause 链上可走查。
 *
 * 未测挂账（wire 级行为，无 sshj fake 先例，T8 冒烟用 sftp_smoke_server.py 补）：
 * 裸 rename（空标志位）撞已存在目标的服务器端 FAILURE、ls 条目 attrs 的 SYMLINK 类型实证、
 * 递归删目录真实下钻、statExistence 预检真实往返。
 */
class SftpClientWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newClient(): SftpClient = SftpClient(knownHosts = File(tmp.root, "known_hosts"))

    /** host 指向 loopback 拒连端口：门控/包装逻辑通过后的真实失败路径可复现（零外部网络） */
    private fun refusedSource() = SourceEntity(
        type = SourceType.SFTP, nickname = "nas", host = "127.0.0.1", port = 1,
        username = "u", password = "plain", shareOrPath = "/root",
    )

    // ---------- 递归删除动作判定（纯函数） ----------

    @Test
    fun deletePlan_symlink_neverRecurse_unlinkOnly() {
        // 红线锚点：symlink 绝不允许出现 RECURSE_DIR（指向目录的软链下钻=误删链外内容）
        assertEquals(SftpDeletePlan.UNLINK_SYMLINK, deletePlanOf(FileMode.Type.SYMLINK))
        assertNotEquals(SftpDeletePlan.RECURSE_DIR, deletePlanOf(FileMode.Type.SYMLINK))
    }

    @Test
    fun deletePlan_directory_recurse() {
        assertEquals(SftpDeletePlan.RECURSE_DIR, deletePlanOf(FileMode.Type.DIRECTORY))
    }

    @Test
    fun deletePlan_regularAndUnknown_remove() {
        assertEquals(SftpDeletePlan.REMOVE, deletePlanOf(FileMode.Type.REGULAR))
        assertEquals(SftpDeletePlan.REMOVE, deletePlanOf(FileMode.Type.UNKNOWN))
        assertEquals(SftpDeletePlan.REMOVE, deletePlanOf(FileMode.Type.FIFO_SPECIAL))
    }

    // ---------- cause 链保留（loopback 拒连零外部网络） ----------

    @Test
    fun rename_connectFailure_resultIsFailure_transportCauseWalkable() = runBlocking {
        val result = newClient().rename(refusedSource(), "/a.mkv", "/b.mkv")
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()!!
        // sshj 连接失败链：TransportException/ConnectException 族——isConnectionDeath 能走查到
        assertTrue("原始传输异常必须在 cause 链上可走查", newClient().isConnectionDeath(ex))
        // 无伪造协议状态码（分类只能依赖真实服务器异常）
        val s = NvWriteErrors.structuredOf(ex)
        assertTrue(s.sftpStatus == null && s.smbStatus == null && s.httpCode == null)
    }

    @Test
    fun delete_connectFailure_resultIsFailure() = runBlocking {
        val result = newClient().delete(refusedSource(), "/dir/", isDir = true)
        assertTrue(result.isFailure)
        assertTrue(newClient().isConnectionDeath(result.exceptionOrNull()!!))
    }

    @Test
    fun mkdir_connectFailure_resultIsFailure() = runBlocking {
        val result = newClient().mkdir(refusedSource(), "/newdir")
        assertTrue(result.isFailure)
        assertTrue(newClient().isConnectionDeath(result.exceptionOrNull()!!))
    }

    // ---------- 调用侧同名预检通道（收藏页与NAS文件管理 T4 销 T2-P2-1） ----------

    @Test
    fun targetExists_precheckFailure_returnsFalse_allowWrite() = runBlocking {
        // 预检失败（loopback 拒连）保守返 false = 放行写——服务器端裸 rename 拒同名是硬保障，
        // 绝不因预检失败阻断合法写（SftpClient.targetExists kdoc 契约）
        assertFalse(newClient().targetExists(refusedSource(), "/maybe-existing.mkv"))
    }

    @Test
    fun repoRename_sftp_precheckFailure_notMisreportedAsNameCollision() = runBlocking {
        // repo 门面 SFTP 分支：预检失败（返 false）→ 继续走裸 rename → 连接失败，
        // 失败 Result 的异常不是 NvNameCollisionException（预检失败不得误报「同名」）
        val repo = com.novax.app.data.NvSourceRepository(sftp = newClient())
        val result = repo.rename(refusedSource(), "/a.mkv", "/b.mkv")
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()!!
        assertFalse("预检失败不得误报同名", ex is com.novax.app.data.fileops.NvNameCollisionException)
        assertTrue(newClient().isConnectionDeath(ex))
    }
}
