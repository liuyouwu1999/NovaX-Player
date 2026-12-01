package com.novax.app.ui.files

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.novax.app.R
import com.novax.app.data.fileops.NvNameCollisionException
import com.novax.app.data.webdav.WebDavStatusException
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 收藏页与NAS文件管理 T4 纯函数锚（JVM，零 Android 依赖）：
 * - [FilesViewModel.writeFailureMessage]：写失败 cause 链 → 三类 UiMessage 资源串映射
 *   （预检同名直映 / 权限 / 同名 / 通用；结构化状态码走查，禁 message.contains）；
 * - [FilesViewModel.batchSummaryMessage]：批量 done/errors/blocked → 汇总消息四态选择
 *   （全在播拒绝 → 在播提示 / 全成 plurals / 全败 plurals / 混合汇总串）。
 *
 * 断言只比对 res id 与 args 形态（资源数值解析归 UI 层；i18n 五语 parity 由
 * LocalizationKeyParityTest 与资源文件本身承担）。
 */
class FilesWriteOpsPureTest {

    private fun smbApiException(status: NtStatus): SMBApiException =
        SMBApiException(status.getValue(), SMB2MessageCommandCode.SMB2_SET_INFO, "simulated smb failure", null)

    // ---- 写失败 → 三类 UiMessage ----

    @Test
    fun precheckNameCollision_mapsToNameExists() {
        // LOCAL exists 预检 / SFTP statExistence 预检 / SMB mkdir 双查预检的统一载体
        assertEquals(
            R.string.files_write_err_name_exists,
            FilesViewModel.writeFailureMessage(NvNameCollisionException("SFTP rename target exists")).res,
        )
        // repo toIo 包装形态（cause 链上）同样直映
        assertEquals(
            R.string.files_write_err_name_exists,
            FilesViewModel.writeFailureMessage(IOException("rename nas: x", NvNameCollisionException("local rename target exists"))).res,
        )
    }

    @Test
    fun webDavCodes_mapThreeWays() {
        assertEquals(
            R.string.files_write_err_permission,
            FilesViewModel.writeFailureMessage(WebDavStatusException(403, "WebDAV MOVE failed: HTTP 403")).res,
        )
        assertEquals(
            R.string.files_write_err_name_exists,
            FilesViewModel.writeFailureMessage(WebDavStatusException(412, "WebDAV MOVE failed: HTTP 412")).res,
        )
        assertEquals(
            R.string.files_write_err_name_exists,
            FilesViewModel.writeFailureMessage(WebDavStatusException(405, "WebDAV MKCOL failed: HTTP 405")).res,
        )
        assertEquals(
            R.string.files_write_err_generic,
            FilesViewModel.writeFailureMessage(WebDavStatusException(500, "WebDAV DELETE failed: HTTP 500")).res,
        )
    }

    @Test
    fun smbAndSftpStatusCodes_mapThreeWays() {
        // SMB：SmbClient mapToIo 包装形态（SMBApiException 在 cause 链 depth=1）
        val wrappedSmb = IOException("rename nas: failure", smbApiException(NtStatus.STATUS_ACCESS_DENIED))
        assertEquals(R.string.files_write_err_permission, FilesViewModel.writeFailureMessage(wrappedSmb).res)
        val smbCollision = IOException("w", smbApiException(NtStatus.STATUS_OBJECT_NAME_COLLISION))
        assertEquals(R.string.files_write_err_name_exists, FilesViewModel.writeFailureMessage(smbCollision).res)
        // SFTP：IOException 子类原样透传（链首即本体）
        assertEquals(
            R.string.files_write_err_permission,
            FilesViewModel.writeFailureMessage(SFTPException(StatusCode.PERMISSION_DENIED, "denied")).res,
        )
        assertEquals(
            R.string.files_write_err_name_exists,
            FilesViewModel.writeFailureMessage(SFTPException(StatusCode.FILE_ALREADY_EXISTS, "dup")).res,
        )
        // OpenSSH 裸 rename 撞目标回 FAILURE：无预检命中时保守通用（同名主拦截在预检，T1 口径）
        assertEquals(
            R.string.files_write_err_generic,
            FilesViewModel.writeFailureMessage(SFTPException(StatusCode.FAILURE, "failure")).res,
        )
    }

    @Test
    fun plainFailures_mapGeneric() {
        assertEquals(R.string.files_write_err_generic, FilesViewModel.writeFailureMessage(IOException("connection refused")).res)
        assertEquals(R.string.files_write_err_generic, FilesViewModel.writeFailureMessage(IllegalStateException("x")).res)
    }

    // ---- 批量汇总消息选择 ----

    @Test
    fun batchSummary_allSuccess_usesClearPlurals() {
        val m = FilesViewModel.batchSummaryMessage(
            done = 3, errors = 0, blocked = 0,
            allClear = R.plurals.files_batch_deleted,
            allFailed = R.plurals.files_delete_failed_count,
            partial = R.string.files_batch_delete_summary,
        )
        assertEquals(R.plurals.files_batch_deleted, m.res)
        assertEquals(3, m.count)
    }

    @Test
    fun batchSummary_allFailed_usesFailedPlurals() {
        val m = FilesViewModel.batchSummaryMessage(
            done = 0, errors = 2, blocked = 0,
            allClear = R.plurals.files_batch_deleted,
            allFailed = R.plurals.files_delete_failed_count,
            partial = R.string.files_batch_delete_summary,
        )
        assertEquals(R.plurals.files_delete_failed_count, m.res)
        assertEquals(2, m.count)
    }

    @Test
    fun batchSummary_mixed_usesPartialSummary() {
        val m = FilesViewModel.batchSummaryMessage(
            done = 2, errors = 1, blocked = 0,
            allClear = R.plurals.files_batch_moved,
            allFailed = R.plurals.files_move_failed_count,
            partial = R.string.files_batch_move_summary,
        )
        assertEquals(R.string.files_batch_move_summary, m.res)
        assertTrue(m.count == null)
        assertEquals(listOf<Any>(2, 1), m.args)
    }

    @Test
    fun batchSummary_allBlockedByPlaying_usesPlayingHint() {
        val m = FilesViewModel.batchSummaryMessage(
            done = 0, errors = 0, blocked = 2,
            allClear = R.plurals.files_batch_deleted,
            allFailed = R.plurals.files_delete_failed_count,
            partial = R.string.files_batch_delete_summary,
        )
        assertEquals(R.string.files_write_err_playing, m.res)
    }
}
