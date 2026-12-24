package com.novax.app.data.smb

import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import jcifs.CIFSException
import jcifs.netbios.NbtException
import jcifs.smb.NtStatus
import jcifs.smb.SmbException
import jcifs.util.transport.ConnectionTimeoutException
import jcifs.util.transport.RequestTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * SmbConnectFailure 结构化分类器锚定（2026-12-24）：每种失败形态按两库源码核实的真实
 * 异常类型构造（见 SmbConnectFailure kdoc 调研注释），NTSTATUS 常量与 jcifs/smbj 双锚
 * （NvFileOpsPolicy 先例）。地址一律用文档保留段（192.168.1.50）与保留域名样例。
 *
 * jcifs SmbAuthException 的构造器为包私有（jcifs.smb 包内），测试无法直接 new——
 * 其带码形态走 SmbException(errcode, cause) 公有构造（SmbAuthException(int) 即委托该
 * 父构造，status/message 逐字节同值）；仅 String 构造的 "Login failed" 形态依赖类型判别，
 * 该路径由生产侧 cause 链保真（SmbClientWriteTest）保障，此处按现状如实挂账不覆盖。
 */
class SmbConnectFailureTest {

    // ---------- 常量双锚：分类器常量 = jcifs NtStatus(int) = smbj mserref NtStatus(long) ----------

    @Test
    fun ntstatusConstants_matchBothLibraries() {
        assertEquals(NtStatus.NT_STATUS_LOGON_FAILURE.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_LOGON_FAILURE)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_LOGON_FAILURE.value,
            SmbConnectFailure.NT_LOGON_FAILURE,
        )
        assertEquals(NtStatus.NT_STATUS_PASSWORD_EXPIRED.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_PASSWORD_EXPIRED)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_PASSWORD_EXPIRED.value,
            SmbConnectFailure.NT_PASSWORD_EXPIRED,
        )
        assertEquals(NtStatus.NT_STATUS_ACCOUNT_DISABLED.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_ACCOUNT_DISABLED)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_ACCOUNT_DISABLED.value,
            SmbConnectFailure.NT_ACCOUNT_DISABLED,
        )
        assertEquals(NtStatus.NT_STATUS_ACCESS_DENIED.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_ACCESS_DENIED)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_ACCESS_DENIED.value,
            SmbConnectFailure.NT_ACCESS_DENIED,
        )
        assertEquals(NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_OBJECT_NAME_NOT_FOUND)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.value,
            SmbConnectFailure.NT_OBJECT_NAME_NOT_FOUND,
        )
        assertEquals(NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_OBJECT_PATH_NOT_FOUND)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.value,
            SmbConnectFailure.NT_OBJECT_PATH_NOT_FOUND,
        )
        assertEquals(NtStatus.NT_STATUS_BAD_NETWORK_NAME.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_BAD_NETWORK_NAME)
        assertEquals(
            com.hierynomus.mserref.NtStatus.STATUS_BAD_NETWORK_NAME.value,
            SmbConnectFailure.NT_BAD_NETWORK_NAME,
        )
        // jcifs 锁定态常量 0xC0000234：smbj 枚举无对应项（message 落 STATUS_OTHER），
        // 只有 jcifs 一侧锚——smbj 路径靠 getStatusCode() 的原始 Long 判别（kdoc 注释见常量）
        assertEquals(NtStatus.NT_STATUS_ACCOUNT_LOCKED_OUT.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_ACCOUNT_LOCKED_OUT)
        assertEquals(NtStatus.NT_STATUS_CONNECTION_REFUSED.toLong() and 0xFFFFFFFFL, SmbConnectFailure.NT_CONNECTION_REFUSED)
    }

    // ---------- 认证失败（AUTH） ----------

    /** smbj 测连真实形态：mapToIo 包 IOException(cause=SMBApiException)，SESSION_SETUP 回 LOGON_FAILURE */
    @Test
    fun `smbj_认证失败_SESSION_SETUP回LOGON_FAILURE归类为AUTH`() {
        val api = SMBApiException(
            0xC000006DL,
            SMB2MessageCommandCode.SMB2_SESSION_SETUP,
            "Authentication failed for 'tester' using NTLM",
            null,
        )
        val e = IOException("connect nas: ${api.message}", api)
        assertEquals(SmbConnectFailure.Kind.AUTH, SmbConnectFailure.classifyConnectFailure(e))
    }

    /** jcifs 列共享真实形态：SmbException(errcode) 的 message 是消息表的可读文案（非常量名） */
    @Test
    fun `jcifs_认证失败_LOGON_FAILURE状态码归类为AUTH`() {
        val e = SmbException(NtStatus.NT_STATUS_LOGON_FAILURE, null)
        // 旧文字匹配正是靠这条可读文案里的 "Logon failure"（ignoreCase）命中——留证
        assertEquals("Logon failure: unknown user name or bad password.", e.message)
        assertEquals(SmbConnectFailure.Kind.AUTH, SmbConnectFailure.classifyShareEnumFailure(e))
        // 列共享入口与连接入口同核心
        assertEquals(SmbConnectFailure.classifyConnectFailure(e), SmbConnectFailure.classifyShareEnumFailure(e))
    }

    // ---------- 账号类（PASSWORD_EXPIRED / ACCOUNT_UNAVAILABLE） ----------

    @Test
    fun `密码过期归类为PASSWORD_EXPIRED`() {
        assertEquals(
            SmbConnectFailure.Kind.PASSWORD_EXPIRED,
            SmbConnectFailure.classifyConnectFailure(
                SMBApiException(0xC0000071L, SMB2MessageCommandCode.SMB2_SESSION_SETUP, "pwd expired", null),
            ),
        )
    }

    @Test
    fun `账号禁用与锁定归类为ACCOUNT_UNAVAILABLE`() {
        assertEquals(
            SmbConnectFailure.Kind.ACCOUNT_UNAVAILABLE,
            SmbConnectFailure.classifyConnectFailure(
                SMBApiException(0xC0000072L, SMB2MessageCommandCode.SMB2_SESSION_SETUP, "account disabled", null),
            ),
        )
        // jcifs 锁定态：message = "NT_STATUS_ACCOUNT_LOCKED_OUT"，旧 smbj 文字匹配接不住该形态
        assertEquals(
            SmbConnectFailure.Kind.ACCOUNT_UNAVAILABLE,
            SmbConnectFailure.classifyShareEnumFailure(SmbException(NtStatus.NT_STATUS_ACCOUNT_LOCKED_OUT, null)),
        )
    }

    // ---------- 权限不足（ACCESS_DENIED，含 DOS 码兼容形态） ----------

    @Test
    fun `smbj权限不足_TREE_CONNECT回ACCESS_DENIED归类为ACCESS_DENIED`() {
        assertEquals(
            SmbConnectFailure.Kind.ACCESS_DENIED,
            SmbConnectFailure.classifyConnectFailure(
                SMBApiException(0xC0000022L, SMB2MessageCommandCode.SMB2_TREE_CONNECT, "Could not connect to share", null),
            ),
        )
    }

    /** jcifs RPC 共享枚举失败以 winerr=true 抛出，getNtStatus() 携 DOS 码 5（ERROR_ACCESS_DENIED） */
    @Test
    fun `jcifs权限不足_DOS错误码5兼容形态归类为ACCESS_DENIED`() {
        assertEquals(
            SmbConnectFailure.Kind.ACCESS_DENIED,
            SmbConnectFailure.classifyShareEnumFailure(SmbException(5, true)),
        )
    }

    /** jcifs NTSTATUS 形态：message 是 "Access is denied."（不含 "access denied" 连串，
     *  旧文字匹配接不住、落兜底），按状态码 0xC0000022 稳定命中 */
    @Test
    fun `jcifs权限不足_NTSTATUS形态按状态码归类为ACCESS_DENIED`() {
        val e = SmbException(NtStatus.NT_STATUS_ACCESS_DENIED, null)
        assertEquals("Access is denied.", e.message) // 旧文字匹配时代的实际消息形态，留证
        assertEquals(SmbConnectFailure.Kind.ACCESS_DENIED, SmbConnectFailure.classifyShareEnumFailure(e))
    }

    // ---------- 业务错误（共享/路径）不误报成凭据 ----------

    /** 红线锚：共享名不存在（BAD_NETWORK_NAME）是业务错误，绝不可落 AUTH/凭据分支 */
    @Test
    fun `共享名不存在归类为SHARE_NOT_FOUND且绝不误报为AUTH`() {
        val kind = SmbConnectFailure.classifyConnectFailure(
            SMBApiException(0xC00000CCL, SMB2MessageCommandCode.SMB2_TREE_CONNECT, "Could not connect", null),
        )
        assertEquals(SmbConnectFailure.Kind.SHARE_NOT_FOUND, kind)
        assertNotEquals(SmbConnectFailure.Kind.AUTH, kind)
    }

    @Test
    fun `路径不存在归类为PATH_MISSING`() {
        assertEquals(
            SmbConnectFailure.Kind.PATH_MISSING,
            SmbConnectFailure.classifyConnectFailure(
                SMBApiException(0xC000003AL, SMB2MessageCommandCode.SMB2_CREATE, "Create failed", null),
            ),
        )
        assertEquals(
            SmbConnectFailure.Kind.PATH_MISSING,
            SmbConnectFailure.classifyConnectFailure(
                SMBApiException(0xC0000034L, SMB2MessageCommandCode.SMB2_CREATE, "Create failed", null),
            ),
        )
    }

    // ---------- 连接被拒绝（REFUSED） ----------

    /** smbj 直抛形态：SocketFactory.createSocket 原始 ConnectException（无中间包装） */
    @Test
    fun `smbj_连接被拒绝_直抛ConnectException归类为REFUSED`() {
        val e = IOException(
            "connect nas: failed to connect to /192.168.1.50 (port 445): ECONNREFUSED (Connection refused)",
            ConnectException("failed to connect to /192.168.1.50 (port 445): ECONNREFUSED (Connection refused)"),
        )
        assertEquals(SmbConnectFailure.Kind.REFUSED, SmbConnectFailure.classifyConnectFailure(e))
    }

    /** jcifs 包装形态：SmbException("Failed to connect: …", TransportException(ConnectException)) */
    @Test
    fun `jcifs_连接被拒绝_三层包装内ConnectException归类为REFUSED`() {
        val e = SmbException(
            "Failed to connect: /192.168.1.50",
            jcifs.util.transport.TransportException(ConnectException("Connection refused")),
        )
        assertEquals(SmbConnectFailure.Kind.REFUSED, SmbConnectFailure.classifyShareEnumFailure(e))
    }

    /** 用户手填 139 端口走 NetBIOS 会话：按公有 errorCode 字段判别（非文字） */
    @Test
    fun `jcifs_139端口NetBIOS会话拒绝_errorCode字段归类为REFUSED`() {
        assertEquals(
            SmbConnectFailure.Kind.REFUSED,
            SmbConnectFailure.classifyConnectFailure(NbtException(NbtException.ERR_SSN_SRVC, NbtException.CONNECTION_REFUSED)),
        )
    }

    // ---------- 连接/响应超时（TIMEOUT） ----------

    /** smbj socket 读超时：reader 线程把 SocketTimeoutException 完成给在途请求，包成 TransportException */
    @Test
    fun `smbj_读超时_SocketTimeoutException在链上归类为TIMEOUT`() {
        val e = TransportException("Read timed out", SocketTimeoutException("Read timed out"))
        assertEquals(SmbConnectFailure.Kind.TIMEOUT, SmbConnectFailure.classifyConnectFailure(e))
    }

    /** smbj 事务超时：Futures.get 把 message 为 null 的 j.u.c.TimeoutException 包进 TransportException */
    @Test
    fun `smbj_事务超时_空message的TimeoutException在链上归类为TIMEOUT`() {
        val e = TransportException(java.util.concurrent.TimeoutException())
        assertEquals(SmbConnectFailure.Kind.TIMEOUT, SmbConnectFailure.classifyConnectFailure(e))
    }

    /** jcifs 建连超时：connTimeout 到点 → ConnectionTimeoutException(SocketTimeoutException) */
    @Test
    fun `jcifs_建连超时_ConnectionTimeoutException归类为TIMEOUT`() {
        val e = SmbException(
            "Failed to connect: /192.168.1.50",
            ConnectionTimeoutException(SocketTimeoutException("connect timed out")),
        )
        assertEquals(SmbConnectFailure.Kind.TIMEOUT, SmbConnectFailure.classifyShareEnumFailure(e))
    }

    /** jcifs 请求应答超时：消息是 "timedout"（无空格），旧文字匹配接不住，按类型命中 */
    @Test
    fun `jcifs_请求应答超时_RequestTimeoutException归类为TIMEOUT`() {
        assertEquals(
            SmbConnectFailure.Kind.TIMEOUT,
            SmbConnectFailure.classifyShareEnumFailure(RequestTimeoutException("smb://192.168.1.50:445/ timedout waiting for response to x")),
        )
    }

    // ---------- 主机名解析失败（DNS） ----------

    /** smbj：Android 侧 UnknownHostException（message 含 "Unable to resolve host"，旧文字匹配本就命中，类型判别后稳定） */
    @Test
    fun `smbj_解析失败_UnknownHostException归类为DNS`() {
        val e = TransportException("Unable to resolve host", UnknownHostException("Unable to resolve host \"nas.local\": No address associated with hostname"))
        assertEquals(SmbConnectFailure.Kind.DNS, SmbConnectFailure.classifyConnectFailure(e))
    }

    /** jcifs：CIFSException("Failed to lookup address for name …", UHE)——消息里没有 "UnknownHost" 字样 */
    @Test
    fun `jcifs_解析失败_深链UnknownHostException归类为DNS`() {
        val e = CIFSException("Failed to lookup address for name nas.local", UnknownHostException("nas.local"))
        assertEquals(SmbConnectFailure.Kind.DNS, SmbConnectFailure.classifyShareEnumFailure(e))
    }

    // ---------- 网络不可达（UNREACHABLE，全仓唯一保留的文字判断） ----------

    @Test
    fun `SocketException含unreachable文字归类为UNREACHABLE`() {
        val e = TransportException("connect failed", SocketException("Network is unreachable"))
        assertEquals(SmbConnectFailure.Kind.UNREACHABLE, SmbConnectFailure.classifyConnectFailure(e))
    }

    @Test
    fun `SocketException不含unreachable文字不误判为UNREACHABLE`() {
        // Connection reset 等普通 SocketException 不得落 UNREACHABLE（落 UNKNOWN，与旧口径一致）
        assertEquals(
            SmbConnectFailure.Kind.UNKNOWN,
            SmbConnectFailure.classifyConnectFailure(TransportException("Connection reset", SocketException("Connection reset"))),
        )
    }

    // ---------- 协商失败（NEGOTIATION） ----------

    @Test
    fun `jcifs_对面仅SMB1_固定文案归类为NEGOTIATION`() {
        val e = SmbException(
            "Failed to connect: /192.168.1.50",
            jcifs.util.transport.TransportException(CIFSException("Server does not support SMB2")),
        )
        assertEquals(SmbConnectFailure.Kind.NEGOTIATION, SmbConnectFailure.classifyShareEnumFailure(e))
    }

    @Test
    fun `jcifs_协商响应无效_固定文案归类为NEGOTIATION`() {
        // "This client is not compatible with the server." 本身是 SmbException——
        // 回归锚：协商标记检查先于类型分支，不得被 SmbException 分支短路漏判
        assertEquals(
            SmbConnectFailure.Kind.NEGOTIATION,
            SmbConnectFailure.classifyShareEnumFailure(SmbException("This client is not compatible with the server.")),
        )
    }

    @Test
    fun `smbj_协商阶段服务器回错误状态_按failedCommand归类为NEGOTIATION`() {
        assertEquals(
            SmbConnectFailure.Kind.NEGOTIATION,
            SmbConnectFailure.classifyConnectFailure(
                SMBApiException(0xC00000BBL, SMB2MessageCommandCode.SMB2_NEGOTIATE, "Failure during dialect negotiation", null),
            ),
        )
    }

    @Test
    fun `jcifs降级专类归类为NEGOTIATION`() {
        assertEquals(
            SmbConnectFailure.Kind.NEGOTIATION,
            SmbConnectFailure.classifyShareEnumFailure(jcifs.smb.SMBProtocolDowngradeException("downgraded")),
        )
    }

    // ---------- 未知形态落 UNKNOWN（上层走既有兜底文案） ----------

    @Test
    fun `不相关异常与裸文字形态落UNKNOWN`() {
        assertEquals(SmbConnectFailure.Kind.UNKNOWN, SmbConnectFailure.classifyConnectFailure(IOException("something broke")))
        assertEquals(SmbConnectFailure.Kind.UNKNOWN, SmbConnectFailure.classifyConnectFailure(RuntimeException("boom")))
        // 裸文字仿冒库消息（无库类型/状态码）：不识别——生产路径 mapToIo/mapShareError 恒保留
        // 原始异常在链上，裸文字只存在于旧测试的合成形态
        assertEquals(
            SmbConnectFailure.Kind.UNKNOWN,
            SmbConnectFailure.classifyConnectFailure(IOException("STATUS_LOGON_FAILURE: x")),
        )
        // WebDAV/Jellyfin/SFTP 异常不含 SMB 类型：不误命中
        assertEquals(SmbConnectFailure.Kind.UNKNOWN, SmbConnectFailure.classifyConnectFailure(IOException("HTTP 404 Not Found")))
    }

    @Test
    fun `异常环防穿透_深度上限内正常返回`() {
        val a = IOException("a")
        val b = IOException("b", a)
        a.initCause(b) // 成环
        assertEquals(SmbConnectFailure.Kind.UNKNOWN, SmbConnectFailure.classifyConnectFailure(a))
    }

    // ---------- 共享枚举类别 → 用户文案映射锁定（字面量在 SmbClient.kt，i18n 白名单豁免） ----------

    @Test
    fun `列共享文案映射_与旧文字匹配时代逐字一致`() {
        assertEquals("SMB 认证失败：账号或密码错误，请检查账号、密码与域设置", smbShareEnumErrorText(SmbConnectFailure.Kind.AUTH, "192.168.1.50", "x"))
        assertEquals("无访问权限：服务器拒绝枚举共享，请确认账号权限", smbShareEnumErrorText(SmbConnectFailure.Kind.ACCESS_DENIED, "192.168.1.50", "x"))
        assertEquals("连接被拒绝：请检查 IP 与端口（SMB 默认 445，NAS 需开启 SMB 服务）", smbShareEnumErrorText(SmbConnectFailure.Kind.REFUSED, "192.168.1.50", "x"))
        assertEquals("无法解析主机：找不到 192.168.1.50，请检查地址拼写或改用 IP", smbShareEnumErrorText(SmbConnectFailure.Kind.DNS, "192.168.1.50", "x"))
        assertEquals("连接超时：服务器响应超时，请检查网络与 NAS 防火墙设置", smbShareEnumErrorText(SmbConnectFailure.Kind.TIMEOUT, "192.168.1.50", "x"))
        assertEquals("网络不可达：无法路由到主机，请确认手机与 NAS 在同一局域网", smbShareEnumErrorText(SmbConnectFailure.Kind.UNREACHABLE, "192.168.1.50", "x"))
        // 旧代码本就没有以下分支的文案：维持「共享列表获取失败 + 底层原文」兜底（含 detail 透传）
        assertEquals(
            "共享列表获取失败: NT_STATUS_PASSWORD_EXPIRED",
            smbShareEnumErrorText(SmbConnectFailure.Kind.PASSWORD_EXPIRED, "192.168.1.50", "NT_STATUS_PASSWORD_EXPIRED"),
        )
        assertEquals(
            "共享列表获取失败: Server does not support SMB2",
            smbShareEnumErrorText(SmbConnectFailure.Kind.NEGOTIATION, "192.168.1.50", "Server does not support SMB2"),
        )
        assertEquals("共享列表获取失败: boom", smbShareEnumErrorText(SmbConnectFailure.Kind.UNKNOWN, "192.168.1.50", "boom"))
    }
}
