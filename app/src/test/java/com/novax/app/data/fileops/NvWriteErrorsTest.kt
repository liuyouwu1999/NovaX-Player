package com.novax.app.data.fileops

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.novax.app.data.webdav.WebDavStatusException
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * T2 写失败 cause 链结构化提取单测（2026-11-30 设计 §3：禁 message.contains，
 * 结构化状态码走查）：客户端写方法保证原始异常在 cause 链（SFTPException 原样透传 /
 * SMBApiException 经 IOException 包装 / WebDavStatusException 原样透传 / 预检同名
 * NvNameCollisionException），NvWriteErrors.structuredOf 是唯一走查点，
 * VM 层（T4）取 Structured 恰一路传 classifyWriteFailure。
 */
class NvWriteErrorsTest {

    private fun smbApiException(status: NtStatus): SMBApiException =
        SMBApiException(status.getValue(), SMB2MessageCommandCode.SMB2_SET_INFO, "simulated smb failure", null)

    private fun sftpException(status: StatusCode): SFTPException = SFTPException(status, "simulated sftp failure")

    // ---------- SMB：包装后仍可走查 ----------

    @Test
    fun smbApiException_wrappedInIOException_extractedAtDepth1() {
        // 复刻 SmbClient.mapToIo 真实包装形态：IOException(what: msg, cause=SMBApiException)
        val original = smbApiException(NtStatus.STATUS_OBJECT_NAME_COLLISION)
        val wrapped = IOException("rename nas: ${original.message}", original)
        val s = NvWriteErrors.structuredOf(wrapped)
        assertEquals(NtStatus.STATUS_OBJECT_NAME_COLLISION.getValue(), s.smbStatus)
        assertNull(s.sftpStatus)
        assertNull(s.httpCode)
        assertFalse(s.nameCollision)
    }

    @Test
    fun smbApiException_direct_isExtractedFromSelf() {
        val s = NvWriteErrors.structuredOf(smbApiException(NtStatus.STATUS_ACCESS_DENIED))
        assertEquals(NtStatus.STATUS_ACCESS_DENIED.getValue(), s.smbStatus)
    }

    // ---------- SFTP：IOException 子类原样透传（链首即本体） ----------

    @Test
    fun sftpException_passThrough_extractedFromSelf() {
        val s = NvWriteErrors.structuredOf(sftpException(StatusCode.PERMISSION_DENIED))
        assertEquals(StatusCode.PERMISSION_DENIED, s.sftpStatus)
        assertNull(s.smbStatus)
        assertNull(s.httpCode)
    }

    @Test
    fun sftpException_nestedInWrapper_extracted() {
        val wrapped = IOException("write nas: failure", sftpException(StatusCode.FILE_ALREADY_EXISTS))
        assertEquals(StatusCode.FILE_ALREADY_EXISTS, NvWriteErrors.structuredOf(wrapped).sftpStatus)
    }

    // ---------- WebDAV：结构化载体原样透传 ----------

    @Test
    fun webDavStatusException_extractedFromSelf() {
        val s = NvWriteErrors.structuredOf(WebDavStatusException(412, "WebDAV MOVE failed: HTTP 412"))
        assertEquals(412, s.httpCode)
        assertNull(s.smbStatus)
        assertNull(s.sftpStatus)
    }

    @Test
    fun webDavStatusException_wrapped_extracted() {
        // 复刻 recoverCatching 的 toIo 包装形态（IOException 原样透传路径之外的双保险形态）
        val wrapped = IOException("rename w: HTTP 405", WebDavStatusException(405))
        assertEquals(405, NvWriteErrors.structuredOf(wrapped).httpCode)
    }

    // ---------- 预检同名（无协议码） ----------

    @Test
    fun nameCollision_onlyFlagSet_noProtocolCodes() {
        val s = NvWriteErrors.structuredOf(NvNameCollisionException("SMB mkdir target exists"))
        assertTrue(s.nameCollision)
        assertNull(s.smbStatus)
        assertNull(s.sftpStatus)
        assertNull(s.httpCode)
    }

    @Test
    fun nameCollision_wrapped_flagStillFound() {
        val wrapped = IOException("mkdir local: target exists", NvNameCollisionException("local mkdir target exists"))
        assertTrue(NvWriteErrors.hasNameCollision(wrapped))
    }

    // ---------- 无结构化码的普通失败 ----------

    @Test
    fun plainIOException_allNulls_noCollision() {
        val s = NvWriteErrors.structuredOf(IOException("connection refused"))
        assertNull(s.smbStatus)
        assertNull(s.sftpStatus)
        assertNull(s.httpCode)
        assertFalse(s.nameCollision)
    }

    @Test
    fun nullThrowable_safeEmptyResult() {
        // 防御：VM 层解包异常前判空失误时不炸（Result.exceptionOrNull 为 null 的形态）
        val s = NvWriteErrors.structuredOf(IOException("x", null))
        assertNull(s.smbStatus)
        assertFalse(s.nameCollision)
    }

    // ---------- 深链与取浅优先 ----------

    @Test
    fun deepChain_findsDeepestProtocolException_withinDepth8() {
        var chain: Throwable = smbApiException(NtStatus.STATUS_ACCESS_DENIED)
        repeat(5) { chain = IOException("layer $it", chain) }
        assertEquals(NtStatus.STATUS_ACCESS_DENIED.getValue(), NvWriteErrors.structuredOf(chain).smbStatus)
    }

    @Test
    fun sameProtocolTwice_takesShallowest() {
        val inner = smbApiException(NtStatus.STATUS_ACCESS_DENIED)
        val middle = IOException("mid", inner)
        val outer = IOException("outer", middle)
        assertEquals(NtStatus.STATUS_ACCESS_DENIED.getValue(), NvWriteErrors.structuredOf(outer).smbStatus)
    }
}
