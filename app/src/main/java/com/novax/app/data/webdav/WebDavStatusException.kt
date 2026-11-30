package com.novax.app.data.webdav

import java.io.IOException

/**
 * WebDAV 写操作失败的结构化载体（2026-11-30 设计 §3/§5.1）：HTTP 状态码随异常携带，
 * 上层沿 cause 链走查（NvWriteErrors.structuredOf）后经
 * NvFileOpsPolicy.classifyWriteFailure 分类（403→权限拒绝、412/405→同名拒绝、
 * 其余→通用失败）——禁 message.contains 文案匹配。
 *
 * message 保留英文诊断原文（i18n 门禁：非 Log 代码零中文字面量；用户可见文案归 T4 资源串，
 * 资源化时脱敏不带服务器路径/URL 明文）。
 */
class WebDavStatusException(
    val httpCode: Int,
    message: String? = null,
    cause: Throwable? = null,
) : IOException(message, cause)
