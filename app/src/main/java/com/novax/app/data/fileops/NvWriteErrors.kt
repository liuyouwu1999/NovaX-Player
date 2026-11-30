package com.novax.app.data.fileops

import com.novax.app.data.webdav.WebDavStatusException
import com.hierynomus.mssmb2.SMBApiException
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import java.io.IOException

/**
 * 本地文件写操作的「目标同名碰撞」异常（2026-11-30 设计 §5.1 同名一律拒绝红线的
 * 预检分支）：SMB/SFTP/WebDAV 的同名拒绝由协议层结构化状态码携带（NTSTATUS /
 * SFTP StatusCode / HTTP 412·405），LOCAL 与协议层 statExistence 双查预检没有协议码
 * 可携带——用本异常类型独立标记，供上层经 [NvWriteErrors] 沿 cause 链识别后直映
 * 「同名」文案。
 *
 * message 用英文诊断原文（i18n 门禁：非 Log 代码零中文字面量；用户可见文案归 T4 资源串）。
 */
class NvNameCollisionException(
    message: String? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * 写失败 cause 链结构化状态码提取（2026-11-30 设计 §3：错误分类走结构化状态码，
 * 禁 message.contains 文案匹配——客户端写方法保证原始异常保留在 cause 链上
 * （SFTPException 本身是 IOException 原样透传，其余经 mapToIo/toIo 包 IOException(cause=原异常)），
 * 本对象做唯一的走查点，VM 层（T4）取 [Structured] 后恰一路传
 * [NvFileOpsPolicy.classifyWriteFailure]。
 */
object NvWriteErrors {

    /**
     * 三协议结构化状态码 + LOCAL 预检同名标记。约定与 [NvFileOpsPolicy.classifyWriteFailure]
     * 一致：正常失败恰一路协议码非空；nameCollision 独立于协议码（LOCAL 预检拒同名场景
     * 全空，VM 层优先按它直映同名文案）。
     */
    data class Structured(
        val smbStatus: Long?,
        val sftpStatus: StatusCode?,
        val httpCode: Int?,
        /** LOCAL/File 预检拒同名（无协议码可携带），独立标记 */
        val nameCollision: Boolean,
    )

    /** cause 链深度上限（对齐 findConnectKind 先例，防异常环） */
    private const val MAX_DEPTH = 8

    /**
     * 沿 cause 链提取首个各协议结构化状态码（含 [t] 自身；SFTPException extends IOException
     * 常为链首自身，SMBApiException 通常在 IOException 包装之内的 depth=1）。
     * 同协议多次出现取链上最浅者；nameCollision 链上任一命中即 true。
     */
    fun structuredOf(t: Throwable): Structured {
        var smbStatus: Long? = null
        var sftpStatus: StatusCode? = null
        var httpCode: Int? = null
        var nameCollision = false
        generateSequence(t as Throwable?) { it.cause }.take(MAX_DEPTH).forEach { cur ->
            when {
                cur is SMBApiException && smbStatus == null -> smbStatus = cur.statusCode
                cur is SFTPException && sftpStatus == null -> sftpStatus = cur.statusCode
                cur is WebDavStatusException && httpCode == null -> httpCode = cur.httpCode
                cur is NvNameCollisionException -> nameCollision = true
            }
        }
        return Structured(smbStatus, sftpStatus, httpCode, nameCollision)
    }

    /** 仅判「预检拒同名」（VM 层同名文案直映的便捷入口） */
    fun hasNameCollision(t: Throwable): Boolean = structuredOf(t).nameCollision
}
