package com.novax.app.data.smb

import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import jcifs.netbios.NbtException
import jcifs.smb.SMBProtocolDowngradeException
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.util.transport.ConnectionTimeoutException
import jcifs.util.transport.RequestTimeoutException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

/**
 * SMB 连接/列共享失败的结构化分类器（纯函数，零 Android 依赖，2026-12-24）。
 *
 * 背景：向导测连（FilesViewModel.mapConnectError，底层 smbj 0.14.0）与「获取共享列表」
 * （SmbClient.mapShareError，底层 jcifs-ng 2.1.10）此前靠 message.contains("LOGON_FAILURE")
 * 这类文字匹配归类——库升级或报错措辞一变就掉进默认分支（对齐 NvFileOpsPolicy 写路径
 * 「禁 message.contains」的既有红线，本次把连接/列共享一段补齐成同样做法）。
 *
 * 判据（两库源码逐路径核实，非猜测，见各分支注释）：
 * - smbj：[SMBApiException.getStatusCode] 的 NTSTATUS Long（认证/账号/权限/共享/路径类），
 *   原始 socket 异常不经包装直抛（ConnectException / SocketTimeoutException / UnknownHostException）；
 * - jcifs-ng：[SmbException.getNtStatus] 的 NTSTATUS Int（含 DOS/Win32 兼容码，如 RPC 枚举
 *   路径的 ERROR_ACCESS_DENIED=5），连接失败统一包成
 *   SmbException("Failed to connect: …", TransportException(原始 IOException))（Transport.java
 *   :769 + SmbTransportImpl.ensureConnected），故按 cause 链走查网络层类型；
 * - 极少数无结构化信号的形态（协商失败的库内固定文案、「网络不可达」的 JDK 文字）保留
 *   最小文字判断，逐处注明来源与稳定性依据。
 *
 * 调用约定：调用方把原始异常（含 cause 链）原样传入——SmbClient 两条链路的
 * mapToIo / mapShareError 均保留 cause（SmbClientWriteTest 有链保留契约锚），分类只依赖
 * 链上的库类型与状态码，绝不对业务文案做 substring。
 */
object SmbConnectFailure {

    /** SMB 连接/列共享失败类别（上层按类别映射既有用户文案，字符串资源零新增） */
    enum class Kind {
        /** 认证失败：账号/密码/域被服务器拒绝（STATUS_LOGON_FAILURE 及 jcifs SmbAuthException 类型） */
        AUTH,

        /** 密码过期（STATUS_PASSWORD_EXPIRED） */
        PASSWORD_EXPIRED,

        /** 账号不可用：被禁用或锁定（STATUS_ACCOUNT_DISABLED / STATUS_ACCOUNT_LOCKED_OUT） */
        ACCOUNT_UNAVAILABLE,

        /** 无访问权限（STATUS_ACCESS_DENIED，含 DOS/Win32 兼容码 ERROR_ACCESS_DENIED=5） */
        ACCESS_DENIED,

        /** 共享名不存在（STATUS_BAD_NETWORK_NAME）——业务错误，绝不可误报成凭据问题 */
        SHARE_NOT_FOUND,

        /** 路径不存在（STATUS_OBJECT_NAME_NOT_FOUND / STATUS_OBJECT_PATH_NOT_FOUND） */
        PATH_MISSING,

        /** 连接被拒绝：端口通着没人听或明确拒绝（TCP RST） */
        REFUSED,

        /** 连接/响应超时（防火墙丢包、主机不在线、对端应答停滞） */
        TIMEOUT,

        /** 主机名解析失败 */
        DNS,

        /** 网络不可达（无法路由） */
        UNREACHABLE,

        /** SMB 协商失败：端口通但对面不是 SMB 服务、或 dialect 不在支持范围 */
        NEGOTIATION,

        /** 无法识别（调用方按既有兜底文案处理，与旧口径一致） */
        UNKNOWN,
    }

    // ---- NTSTATUS 常量（数值以 jcifs-ng 2.1.10 jcifs/smb/NtStatus.java 源码为准，并用 smbj
    // 0.14.0 com.hierynomus.mserref.NtStatus 枚举逐项交叉锚定进 SmbConnectFailureTest——
    // 同 NvFileOpsPolicy 先例：常量值必须双锚，防上游或笔误漂移）。

    /** NTSTATUS STATUS_LOGON_FAILURE：账号或密码错误 */
    const val NT_LOGON_FAILURE = 0xC000006DL

    /** NTSTATUS STATUS_PASSWORD_EXPIRED */
    const val NT_PASSWORD_EXPIRED = 0xC0000071L

    /** NTSTATUS STATUS_ACCOUNT_DISABLED */
    const val NT_ACCOUNT_DISABLED = 0xC0000072L

    /** NTSTATUS STATUS_ACCOUNT_LOCKED_OUT（⚠ smbj mserref 枚举无此项，message 显示 STATUS_OTHER，
     *  但 getStatusCode() 仍携真实码——旧文字匹配在 smbj 路径因此从未命中过锁定态，此处按码修复） */
    const val NT_ACCOUNT_LOCKED_OUT = 0xC0000234L

    /** NTSTATUS STATUS_ACCESS_DENIED（MS [MS-ERREF]） */
    const val NT_ACCESS_DENIED = 0xC0000022L

    /** DOS/Win32 兼容形态 ERROR_ACCESS_DENIED(5)：jcifs RPC 共享枚举失败以
     *  SmbException(retval, winerr=true) 抛出，getNtStatus() 原样携带 Win32 码（同 NvFileOpsPolicy 口径） */
    const val NT_ACCESS_DENIED_DOS = 0x5L

    /** NTSTATUS STATUS_OBJECT_NAME_NOT_FOUND（末段缺失） */
    const val NT_OBJECT_NAME_NOT_FOUND = 0xC0000034L

    /** NTSTATUS STATUS_OBJECT_PATH_NOT_FOUND（上级目录缺失） */
    const val NT_OBJECT_PATH_NOT_FOUND = 0xC000003AL

    /** NTSTATUS STATUS_BAD_NETWORK_NAME：树连接的共享名不存在 */
    const val NT_BAD_NETWORK_NAME = 0xC00000CCL

    /** NTSTATUS STATUS_CONNECTION_REFUSED（jcifs NbtStatus/SSN 层拒绝码形态） */
    const val NT_CONNECTION_REFUSED = 0xC0000236L

    /** cause 链走查深度上限（对齐 findConnectKind / NvWriteErrors 先例，防异常环） */
    private const val MAX_DEPTH = 8

    /**
     * 连接失败入口（向导测连 smbj / 浏览播放链路两库混用）。
     * 与 [classifyShareEnumFailure] 当前共用同一判定核心；拆成两个入口是让调用方语义
     * 明确（测连 vs 列共享），后续若列共享出现特有状态码（如 srvsvc RPC 专属码）有落点。
     */
    fun classifyConnectFailure(e: Throwable): Kind = classify(e)

    /** 列共享失败入口（SmbClient.listShares，jcifs-ng 独立短连接） */
    fun classifyShareEnumFailure(e: Throwable): Kind = classify(e)

    /**
     * 单一判定核心：沿 cause 链逐层（同层先结构化后网络层），首个命中即返回；
     * 两库类型不在同一继承树（smbj 全家 RuntimeException，jcifs 全家 IOException），
     * 不存在同层撞型。无任何可识别形态 → [Kind.UNKNOWN]（永不抛异常，分类路径不得成崩溃点）。
     */
    private fun classify(e: Throwable): Kind {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < MAX_DEPTH) {
            // 协商文案标记先于类型检查：典型形态本身就是 jcifs SmbException/CIFSException
            //（如 "This client is not compatible with the server."），放进 when 的类型分支会
            // 被 SmbException 分支短路而漏判
            if (isNegotiationMarker(cur)) return Kind.NEGOTIATION
            when {
                // ---- smbj 结构化：SMBApiException 携 NTSTATUS Long（认证失败 = SESSION_SETUP 回
                // STATUS_LOGON_FAILURE，SMBSessionBuilder.setupSession 直抛不经 establish 的
                // IOException catch——SMBApiException 是 RuntimeException 原样穿透）----
                cur is SMBApiException -> statusKindOf(cur.statusCode, cur.failedCommand)?.let { return it }

                // ---- jcifs 结构化：SmbAuthException 子类先行（String 构造形态如 "Login failed"
                // 的 status 落 UNSUCCESSFUL，类型本身即认证判别；构造器包私有，测试经公有
                // SmbException(errcode, cause) 走同值状态路径锚定）----
                cur is SmbAuthException -> return Kind.AUTH
                cur is SmbException -> statusKindOf(cur.ntStatus.toLong() and 0xFFFFFFFFL, null)?.let { return it }

                // jcifs 协商降级专类（对面只有 SMB1 而本端 min=SMB2 的显式判别类）
                cur is SMBProtocolDowngradeException -> return Kind.NEGOTIATION

                // ---- 网络层按类型：jcifs 把原始 socket 异常包在
                // SmbException("Failed to connect: …", TransportException(cause)) 里，smbj 直抛或
                // 包进 TransportException，故必须走链查类型 ----
                cur is ConnectException -> return Kind.REFUSED
                // 用户手填 139 端口走 NetBIOS 会话：拒绝形态带公有 errorCode 字段（非 message 文字）
                cur is NbtException && cur.errorCode == NbtException.CONNECTION_REFUSED -> return Kind.REFUSED
                cur is SocketTimeoutException -> return Kind.TIMEOUT
                // smbj 事务超时：Futures.get(timeout) 把 java.util.concurrent.TimeoutException 包进
                // TransportException（Futures.java:46-47），message 为 null 的形态旧文字匹配接不住
                cur is TimeoutException -> return Kind.TIMEOUT
                // jcifs 建连等待超时（主线程 responseTimeout 先于底层 connect 到点）与请求应答超时
                cur is ConnectionTimeoutException -> return Kind.TIMEOUT
                cur is RequestTimeoutException -> return Kind.TIMEOUT
                cur is UnknownHostException -> return Kind.DNS
                // 网络不可达：JDK/Android 对 EHOSTUNREACH/ENETUNREACH 只给 SocketException + 文字
                //（无独立类型与错误码），全仓唯一保留的网络层文字判断——JDK errno 文案数十年来
                // 稳定为 "Network is unreachable" / "No route to host"，只认前者（后者旧口径本就
                // 匹配不到，维持现状不猜升格）。ConnectException 已在其上先行返回，不会撞型。
                cur is SocketException && cur.message?.contains("unreachable", ignoreCase = true) == true -> {
                    return Kind.UNREACHABLE
                }

                else -> Unit
            }
            cur = cur.cause
            depth++
        }
        return Kind.UNKNOWN
    }

    /**
     * NTSTATUS → 类别（查不到回 null 继续走链）。jcifs 的 getNtStatus() 是 Int，调用方已做
     * `and 0xFFFFFFFFL` 归一；DOS 码 5 与 NTSTATUS 0xC0000022 同义收录（见常量注释）。
     */
    private fun statusKindOf(status: Long, failedCommand: SMB2MessageCommandCode?): Kind? = when {
        status == NT_LOGON_FAILURE -> Kind.AUTH
        status == NT_PASSWORD_EXPIRED -> Kind.PASSWORD_EXPIRED
        status == NT_ACCOUNT_DISABLED || status == NT_ACCOUNT_LOCKED_OUT -> Kind.ACCOUNT_UNAVAILABLE
        status == NT_ACCESS_DENIED || status == NT_ACCESS_DENIED_DOS -> Kind.ACCESS_DENIED
        status == NT_OBJECT_NAME_NOT_FOUND || status == NT_OBJECT_PATH_NOT_FOUND -> Kind.PATH_MISSING
        status == NT_BAD_NETWORK_NAME -> Kind.SHARE_NOT_FOUND
        status == NT_CONNECTION_REFUSED -> Kind.REFUSED
        // 协商阶段服务器回错误状态（SMBProtocolNegotiator.negotiateDialect 直抛）：
        // 失败命令字是结构化判别，不依赖任何文案
        failedCommand == SMB2MessageCommandCode.SMB2_NEGOTIATE -> Kind.NEGOTIATION
        else -> null
    }

    // ---- 协商失败的无状态码形态：两库只在 message 里给固定英文串（源码常量，非用户数据，
    // 大小写敏感精确匹配防误伤）。这是"实在没有结构化信号"的保留项：库大版本升级若改措辞，
    // 该形态回落 UNKNOWN → 既有兜底文案，与旧文字匹配的退化行为一致，只是范围收窄到这一族。 ----

    /** jcifs-ng 2.1.10 / smbj 0.14.0 协商失败固定文案（含来源路径） */
    private val NEGOTIATION_MARKERS = listOf(
        // jcifs SmbTransportImpl.negotiate：对面仅 SMB1 而本端 min=SMB202（本项目 listShares 固定配置）
        "Server does not support SMB2",
        // jcifs SmbTransportImpl.doConnect：协商响应 isValid 不通过（"This client is not compatible with the server."）
        "not compatible with the server",
        // jcifs 多协议协商响应方言非法（源码原串把 version 拼成 "verison"，取稳定前缀避开上游笔误）
        "invalid dialect",
        // smbj multiProtocolNegotiate：对面回的不是 SMB2 NEGOTIATE 包（如 445 上挂了 HTTP 服务）
        "Expected a SMB2 NEGOTIATE Response",
    )

    private fun isNegotiationMarker(t: Throwable?): Boolean =
        t?.message?.let { m -> NEGOTIATION_MARKERS.any { m.contains(it) } } == true
}
