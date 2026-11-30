package com.novax.app.data.fileops

import com.novax.app.data.NvPaths
import com.novax.app.data.smb.SmbShareRoot
import com.novax.app.player.SOFT_ROUTE_KEY_PREFIX
import net.schmizz.sshj.sftp.Response.StatusCode

/**
 * NAS / 本地文件写操作（rename / delete / move / mkdir，2026-11-30 设计 §5.1/§5.2/§5.3）
 * 纯函数策略层。
 *
 * 职责：写失败结构化分类、move 目标推导、SMB 同共享/虚拟根门控、移动防环、软解路由键重建计划。
 * 全部零 Android 框架依赖、零 IO（对齐 SourceSavePolicy / SmbShareRoot 惯例），JVM 单测全覆盖。
 *
 * 调用约定（[classifyWriteFailure]）：调用方按协议恰传一路结构化状态码（SMB NTSTATUS Long /
 * SFTP StatusCode 枚举 / WebDAV HTTP Int），其余两路传 null；约定外输入（全空/多路同传）
 * 保守回 [WriteErrorKind.GENERIC]——分类器永不抛异常，错误分类路径不得反成崩溃点。
 */
object NvFileOpsPolicy {

    /** 写失败归类：权限拒绝（专用文案）/ 目标同名碰撞（同名拒绝文案）/ 通用失败（脱敏文案） */
    enum class WriteErrorKind { PERMISSION_DENIED, NAME_COLLISION, GENERIC }

    // ---- SMB NTSTATUS 常量（smbj SMBApiException.getStatusCode() 产物）。
    // 数值经 smbj 0.14.0 NtStatus 枚举字节码锚定并交叉锚定进测试（STATUS_ACCESS_DENIED=
    // 3221225506=0xC0000022、STATUS_OBJECT_NAME_COLLISION=3221225525=0xC0000035）。
    // ⚠ 设计/简报原文曾写 STATUS_OBJECT_NAME_COLLISION=0xC0000047——该值在 smbj NtStatus
    // 枚举与 MS [MS-ERREF] NTSTATUS 表中均不存在（0xC0000035 才是 OBJECT_NAME_COLLISION，
    // 0xC0000034=OBJECT_NAME_NOT_FOUND 相邻同族），以依赖字节码为准修正。

    /** NTSTATUS STATUS_ACCESS_DENIED（MS [MS-ERREF] NTSTATUS 表） */
    const val SMB_STATUS_ACCESS_DENIED = 0xC0000022L

    /** NTSTATUS STATUS_OBJECT_NAME_COLLISION（MS [MS-ERREF] NTSTATUS 表；简报原文 0xC0000047 系笔误，见上注） */
    const val SMB_STATUS_OBJECT_NAME_COLLISION = 0xC0000035L

    /**
     * 兼容形态：DOS 系错误码 ERROR_ACCESS_DENIED(5)。部分老 NAS / SMB1 错误风格兼容层
     * 以 DOS 错误码而非 NTSTATUS 上报同一「访问被拒」条件，保守收录——0x5 不与任何其他
     * 语义冲突，误收面为零（简报「按需补 0x5 兼容形态」项）。
     */
    const val SMB_STATUS_ACCESS_DENIED_DOS = 0x5L

    /**
     * 写失败三路结构化分类（设计 §3 约束：禁 message.contains 文案匹配）。
     * 调用约定见类 kdoc：恰一路非空；约定外回 GENERIC。
     */
    fun classifyWriteFailure(smbStatus: Long?, sftpStatus: StatusCode?, httpCode: Int?): WriteErrorKind {
        val provided = listOfNotNull(smbStatus, sftpStatus, httpCode)
        if (provided.size != 1) return WriteErrorKind.GENERIC
        return when {
            smbStatus != null -> when (smbStatus) {
                SMB_STATUS_ACCESS_DENIED, SMB_STATUS_ACCESS_DENIED_DOS -> WriteErrorKind.PERMISSION_DENIED
                SMB_STATUS_OBJECT_NAME_COLLISION -> WriteErrorKind.NAME_COLLISION
                else -> WriteErrorKind.GENERIC
            }
            sftpStatus != null -> when (sftpStatus) {
                StatusCode.PERMISSION_DENIED -> WriteErrorKind.PERMISSION_DENIED
                // 部分服务器撞已存在目标显式回 FILE_ALREADY_EXISTS（SFTPv3+ 状态码 11）——
                // 同名拒绝红线的直证形态，归同名。OpenSSH 裸 rename 撞目标回 FAILURE 保持
                // GENERIC 不猜测性升格：同名主拦截在调用侧 statExistence 预检（设计 §5.1）。
                StatusCode.FILE_ALREADY_EXISTS -> WriteErrorKind.NAME_COLLISION
                else -> WriteErrorKind.GENERIC
            }
            else -> when (httpCode) {
                403 -> WriteErrorKind.PERMISSION_DENIED   // RFC 9110 Forbidden：账号无写权限
                412 -> WriteErrorKind.NAME_COLLISION      // MOVE 恒带 Overwrite: F，目标存在=412
                405 -> WriteErrorKind.NAME_COLLISION      // MKCOL 撞已存在集合=405（非 412）
                else -> WriteErrorKind.GENERIC
            }
        }
    }

    /**
     * move 目标全路径推导（纯推导零 IO）：目标目录 + 原名（NvPaths.join/normalize 口径）。
     * 空名/"."/".." 经 NvPaths.join 回落目录自身 → 由调用侧同名拒绝/防环判定兜底；
     * 不在此做本地非法字符校验（设计非目标：服务器裁决）。
     */
    fun moveTargetPath(dirPath: String, fileName: String): String = NvPaths.join(dirPath, fileName)

    /**
     * SMB 源该路径可写（源级门控，设计 §5.1「未选共享」特判）：
     * - shareOrPath 空/空白 = 未选共享（虚拟根共享枚举 + /@share 兜底直列形态）→ 整源禁写
     *   （判据与设计口径一致 = shareOrPath.isNotBlank()）；
     * - 路径本身带 /@share/ 虚拟前缀 → fail-closed：配置了共享的客户端拿虚拟路径写盘，
     *   会在共享里字面创建 "@share" 目录，绝不放行；
     * - 裸虚拟根前缀（"/@share" 或 "/@share/"，无共享名段）→ fail-closed：shareNameOf 对
     *   无名形态返 null 会被误判成「普通共享内路径」放行，此处精确相等先行拒绝
     *   （T1 复审移交 T2 的顺手加固，用例名注明「裸虚拟根前缀拒绝」）。
     */
    fun isWritableSmbPath(shareOrPath: String?, path: String): Boolean {
        if (shareOrPath.isNullOrBlank()) return false
        val n = NvPaths.normalize(path)
        if (n == SmbShareRoot.PREFIX || n == "${SmbShareRoot.PREFIX}/") return false
        return SmbShareRoot.shareNameOf(path) == null
    }

    /**
     * 「移动到…」目标与来源同共享判定（设计 §5.1：跨共享拒绝）：
     * - shareOrPath 空 = 整源禁写，恒 false；
     * - 目标带 /@share/<名>/ 虚拟前缀 → 解析共享名与配置共享比较（ignoreCase，Windows/Samba
     *   共享名不分大小写）；
     * - 目标为普通共享内路径（含根 "/"，配置共享源的正常浏览形态）→ 恒 true（同源即同共享）。
     * 配置共享名提取镜像 SmbClient.createEntry 口径（trim + 去前导 '/'）。
     */
    fun sameSmbShare(shareOrPath: String?, targetPath: String): Boolean {
        val configured = shareOrPath?.trim()?.trimStart('/')
        if (configured.isNullOrEmpty()) return false
        val targetShare = SmbShareRoot.shareNameOf(targetPath) ?: return true
        return targetShare.equals(configured, ignoreCase = true)
    }

    /**
     * 移动防环（设计 §5.3）：目标目录等于来源，或目标目录在来源目录之内（移入自身子树，
     * 服务器端 rename 会成环自吞）→ true。参数序按 NvPaths.isChildOf(dir, child) 既有签名
     * 定为 isChildOf(fromPath, toDirPath) = toDirPath 在 fromPath 之内（简报原文参数序与
     * 该语义相反，依「看 NvPaths 既有签名定参数序」指令修正）。
     * 来源是文件、目标=其父目录不判环：目标==原路径由同名拒绝兜底（设计「同名一律拒绝」红线）。
     */
    fun isMoveIntoSelf(fromPath: String, toDirPath: String): Boolean {
        val from = NvPaths.normalize(fromPath)
        val to = NvPaths.normalize(toDirPath)
        if (from == to) return true
        return NvPaths.isChildOf(fromPath, toDirPath)
    }

    // ---- 软解路由键（novax_softroute_<播放地址>，DataStore novax_player_prefs）----
    // Uri.encode 属 android.net，键串组装拆成「输入已编码段」的纯函数；encode 组装留给
    // 调用侧（T4/T7 经 NvPlaybackLauncher.novaxUrl，或经 [novaxUrlBody] 传已编码段）。

    /**
     * novax:// 播放地址本体（与 NvPlaybackLauncher.buildNovaxUrl / NvDataSource 同构口径）：
     * "novax://<id>" + 路径段。encodedNormalizedPath 必须是
     * Uri.encode(NvPaths.normalize(path), "/") 之后的产物，本函数不再加工。
     */
    fun novaxUrlBody(sourceId: Long, encodedNormalizedPath: String): String =
        "novax://$sourceId$encodedNormalizedPath"

    /** 软解路由 DataStore 键构造（PlayerActivity 同式：前缀 + 播放地址原串） */
    fun softRouteKeyOf(novaxUrlOrAbsPath: String): String = SOFT_ROUTE_KEY_PREFIX + novaxUrlOrAbsPath

    /**
     * 软解路由键重建计划（设计 §5.2-4-3）：文件改名/移动后按 (old, new) 严格重建键对——
     * 输入=两侧完整播放地址（NAS=novax:// 已编码形态，LOCAL=绝对路径原串），输出=(旧键, 新键)，
     * 调用侧读旧键值写新键删旧键。地址未变化（old == new，如同目录同名 no-op）→ null = 无需迁移。
     */
    fun planSoftRouteKeyRename(oldUrlOrAbsPath: String, newUrlOrAbsPath: String): Pair<String, String>? =
        if (oldUrlOrAbsPath == newUrlOrAbsPath) null
        else softRouteKeyOf(oldUrlOrAbsPath) to softRouteKeyOf(newUrlOrAbsPath)
}
