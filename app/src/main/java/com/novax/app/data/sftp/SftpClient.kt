package com.novax.app.data.sftp

import android.util.Log
import com.novax.app.data.NvFileEntry
import com.novax.app.data.NvPaths
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.privacy.NvPrivacyRedactor
import com.novax.app.data.smb.NvNetTuning
import com.novax.app.data.smb.SmbRandomReadStream
import com.novax.app.data.smb.SmbReadMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.sftp.SFTPClient
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * SFTP 客户端（sshj 封装）——对齐 [com.novax.app.data.smb.SmbClient] 的 API（2026-09-29 落地）。
 *
 * 连接模型：进程内按 "host:port:user:root" 维护常驻 [SSHClient]（其上开一条 SFTP 子系统通道）
 * 缓存；DataSource 每次打开的 RemoteFile 句柄挂在缓存的 SFTPClient 上，seek（重新 open）
 * 只发定址 READ，绝不重新 connect/authenticate。连接建立次数 = 播放会话数。
 *
 * 与 SMB 的差异（kdoc 明示）：**单通道**，不区分 SMB 的 play/main/thumb 连接通道——
 * sshj 的请求/应答按 id 多路复用，一条 SFTP 子系统通道上并发读写天然安全；NAS 的 SFTP
 * 子系统并发上限普遍低于 SMB 会话上限，多开通道收益为负。故 [openReadBlocking] 不带
 * lane 参数，浏览与播放共用条目；驱逐只发生在探活失败（[ensureConnected]）时。
 *
 * 读路径：[SftpReadHandle] 适配 sshj RemoteFile 到 smb 的 [SmbRandomReadStream]，
 * 大块缓冲/预读/僵死看门狗整条管线复用（单请求读长 256KB，见 [SFTP_MAX_READ_BYTES] kdoc）。
 *
 * Host key 校验：TOFU（trust on first use）——首连把服务器公钥指纹（SHA-256，OpenSSH
 * known_hosts 同款 `SHA256:<b64无填充>` 格式）记入 filesDir 下 sftp_known_hosts
 * （[SftpKnownHosts]；不用 DataStore：连接建立有阻塞路径，DataStore 同步读需 runBlocking），
 * 复连一致放行、不一致抛中文可行动错误；删除源时清对应指纹行（[evictConnectionsAndTrust]；
 * 编辑保存只驱逐连接不清指纹——2026-11-01 spec §1），「删除源重新添加」即重置信任。
 * known-hosts 未初始化时直接抛错拒绝建链（E2-2，
 * 不再回落 accept-all：attach 已前移 NvApp.onCreate，正常路径必先初始化）。
 *
 * 联调注记：list/open/fileSize 的**真实服务器路径**（家目录相对路径、非 ASCII 文件名、
 * symlink、权限拒绝等）待真源联调验证（一期仅 JVM 单测覆盖纯函数与内存 fake 语义）。
 */
class SftpClient(
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** known-hosts 指纹文件（filesDir 下）；null = 未初始化，建链直接抛错（E2-2，见类 kdoc） */
    private val knownHosts: File? = null,
) {

    private class PooledEntry(val ssh: SSHClient, val sftp: SFTPClient)

    init {
        // 2026-11-02 SFTP 传输层修复（sshj × Android 系统提供器撞名）：sshj 首次加密操作会
        // register()——实例化自带依赖 bcprov 的 BouncyCastleProvider 并把名字 "BC" 记为默认
        // 安全提供器；但 Android 系统里同名 "BC"（兼容残留版，被系统裁剪得只剩证书类用途）
        // 已占住注册名，sshj 只跳过注册、仍按名字 "BC" 记账 → 之后所有算法请求都打到空壳上
        // 必挂（API 35 实测：no such algorithm: X25519/EC/SHA-256 for provider BC，任何
        // KEX 皆死，SFTP 在现代 Android 完全无法建链——JVM 单测走 fake 传输层所以一直没暴露）。
        // 这里禁用其 BC 注册，并把可能已被缓存的名字记账纠回平台默认 JCE（conscrypt，算法
        // 齐全）。幂等；SFTP 是全 app 唯一 sshj 加密消费方，接线放此即可
        // （SftpTransportProviderWiringTest 锚定）。
        // 2026-11-10 升级 0.41.2（审计 D2）：setSecurityProvider(null) 在 0.41.2 会连带把
        // registerBouncyCastle 重置为 null（=注册开关回默认，字节码实证 setSecurityProvider
        // offset 4-10）——顺序必须「先纠记账、后禁注册」，否则禁用被下一条覆盖，注册回潮。
        SecurityUtils.setSecurityProvider(null)
        SecurityUtils.setRegisterBouncyCastle(false)
    }

    private val pool = ConcurrentHashMap<String, PooledEntry>()

    /** TOFU 指纹存储（[knownHosts] 未注入时为 null，见类 kdoc） */
    private val knownHostsStore: SftpKnownHosts? = knownHosts?.let(::SftpKnownHosts)

    /** 死连接关闭走后台守护线程（对齐 SmbClient evict 理由：半死 socket 上的 close 可阻塞满超时） */
    private val closeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NvSftpClose").apply { isDaemon = true }
    }

    /** 池键前缀（不含口令哈希）：[evictConnections] 按前缀匹配驱逐；[keyOf] = 前缀 + 口令哈希 */
    private fun poolPrefixOf(source: SourceEntity): String =
        "sftp://${source.username.trim()}@${source.host.trim()}:${portOf(source)}/${source.shareOrPath.trim()}/"

    /** 池键：同 host+port+username+root 复用同一条 SSH 连接（口令变更 → 新键，不串号） */
    fun keyOf(source: SourceEntity): String =
        poolPrefixOf(source) +
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(com.novax.app.data.NvSecrets.decrypt(source.password).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

    /**
     * 验证源可连：建立/复用连接并探活根——配了根路径时 stat 该目录（提前暴露路径错误），
     * 未配根 stat "."（家目录）。成功后条目留在池中供 list/openRead 复用。
     * H-1（2026-10-18 发布终审）：stat 撞上连接死亡（半开 TCP）时驱逐重试一次——
     * 探活 isAlive 探不出半开，不驱逐会让「测试连接」在本会话内反复假失败。
     */
    suspend fun connect(source: SourceEntity): Result<Unit> = withContext(io) {
        runCatching {
            try {
                probeRoot(source)
            } catch (e: Exception) {
                if (!isConnectionDeath(e) || e is CancellationException) throw e
                evictEntry(source)
                Log.w("NvSftp", "connect hit dead link, evicted+retry: ${e.message}")
                probeRoot(source)
            }
        }.recoverCatching { e -> throw mapToIo(e, "connect ${source.nickname}") }
    }

    private fun probeRoot(source: SourceEntity) {
        val entry = ensureConnected(source)
        val root = SftpPaths.remotePath(source.shareOrPath.trim(), "/")
        val attrs = entry.sftp.stat(root)
        // FileMode.Type 为普通枚举（javap 核实）：DIRECTORY/REGULAR/SYMLINK/…
        require(attrs.type == net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY) {
            "源根不是目录: ${source.shareOrPath} (${source.nickname})"
        }
    }

    /** 列目录（[dirPath] 为统一路径表示，"/" 为源根）。目录在前、名称排序，与其他源一致。
     *  H-1：连接死亡（半开 TCP 上 ls 才炸）驱逐重建后重试一次——对齐 SmbClient 的
     *  isClosedHandleError 驱逐重试体系 */
    suspend fun list(source: SourceEntity, dirPath: String): Result<List<NvFileEntry>> =
        runCatching {
            withContext(io) {
                val dir = NvPaths.asDirectory(dirPath)
                val remote = SftpPaths.remotePath(source.shareOrPath, dirPath)
                try {
                    lsInto(source, remote)
                } catch (e: Exception) {
                    if (!isConnectionDeath(e) || e is CancellationException) throw e
                    evictEntry(source)
                    Log.w("NvSftp", "list hit dead link, evicted+retry: ${e.message}")
                    lsInto(source, remote)
                }
                    .asSequence()
                    .filter { it.name != "." && it.name != ".." && it.name.isNotBlank() }
                    .map { SftpEntries.toEntry(dir, it) }
                    .sortedWith(compareByDescending<NvFileEntry> { it.isDir }.thenBy { it.name.lowercase() })
                    .toList()
            }
        }.recoverCatching { e -> throw mapToIo(e, "list ${source.nickname} $dirPath") }

    private fun lsInto(source: SourceEntity, remotePath: String) =
        ensureConnected(source).sftp.ls(remotePath)

    /** 打开随机读流（从 [offset] 起）。协程版：跑 [io] 调度器 */
    suspend fun openRead(source: SourceEntity, path: String, offset: Long): InputStream =
        withContext(io) { openReadBlocking(source, path, offset) }

    /**
     * [openRead] 的阻塞版本：供 ExoPlayer 加载线程直接调用（非协程上下文）。
     * 无 lane 参数（单通道，见类 kdoc）；僵死回调语义与 SMB 相同。
     * H-1（2026-10-18 发布终审）：open 撞上连接死亡（半开 TCP——探活 isAlive 探不出，
     * 只有真发请求才炸）时驱逐重建后重试一次。中流读死不在此处：流抛错 → ExoPlayer
     * stall/forceRePrepare → 重新 openReadBlocking 走到本驱逐重试 → 恢复（对齐 SmbClient
     * 「DiskShare has already been closed」驱逐重链同款自愈闭环）。
     */
    fun openReadBlocking(
        source: SourceEntity,
        path: String,
        offset: Long,
        maxBlockBytes: Int? = null,
        onStalled: (() -> Unit)? = null,
    ): InputStream {
        val entry = try {
            ensureConnected(source)
        } catch (e: Exception) {
            throw mapToIo(e, "openRead(session) $path")
        }
        val remote = SftpPaths.remotePath(source.shareOrPath, path)
        val file = try {
            entry.sftp.open(remote, EnumSet.of(net.schmizz.sshj.sftp.OpenMode.READ))
        } catch (e: Exception) {
            if (e is CancellationException || !isConnectionDeath(e)) throw e
            evictEntry(source)
            // 隐私红线（Task 7）：path 与 SSHJ 异常 message 都可能含远程路径，出口过脱敏
            Log.w(
                "NvSftp",
                NvPrivacyRedactor.redactText("openRead hit dead link, evicted+retry: $path (${e.message})", null),
            )
            try {
                ensureConnected(source).sftp.open(remote, EnumSet.of(net.schmizz.sshj.sftp.OpenMode.READ))
            } catch (e2: Exception) {
                throw mapToIo(e2, "openRead $path")
            }
        }
        try {
            return SmbRandomReadStream(
                SftpReadHandle(file),
                // SFTP 单请求读长 256KB（见 SFTP_MAX_READ_BYTES）；块上限照走 SMB 调优链
                SFTP_MAX_READ_BYTES,
                offset,
                maxBlockBytes
                    ?: NvNetTuning.blockBytesOverride
                    ?: SmbReadMath.MAX_STREAM_BLOCK_BYTES,
                enablePrefetch = NvNetTuning.prefetchEnabled,
                onStalled = onStalled,
            )
        } catch (e: Exception) {
            runCatching { file.close() }
            throw mapToIo(e, "openRead $path")
        }
    }

    /**
     * 单文件大小（字节；未知/失败 -1，同 SMB/WebDAV 契约：长度缺失只降级 seek 质量，
     * 不阻断起播）。SFTPClient.stat().size（SSH_FXP_STAT SIZE 位必含常规文件大小）。
     */
    fun fileSizeBlocking(source: SourceEntity, path: String): Long = try {
        val entry = ensureConnected(source)
        val size = entry.sftp.stat(SftpPaths.remotePath(source.shareOrPath, path)).size
        if (size >= 0) size else -1L
    } catch (e: Exception) {
        Log.d("NvPerf", "sftp fileSize fallback (-1): ${e.message}")
        -1L
    }

    // ---------- 写操作（2026-11-30 设计 §5.1：同名一律拒绝——裸 rename 空标志位，禁 OVERWRITE） ----------
    // 失败语义：SFTPException extends IOException 原样透传（getStatusCode 通道即异常本体）；
    // 预检拒同名抛 NvNameCollisionException（IOException 子类）原样透传；连接死亡经 writeOp
    // 驱逐重试一次；其余非 IO 异常经 mapToIo 包 IOException(cause=原异常)。全链 cause 可走查，
    // 上层经 NvWriteErrors.structuredOf 提取后调 NvFileOpsPolicy.classifyWriteFailure 分类。

    /**
     * 重命名/移动（同源内）：**裸 rename（RenameFlags 空集）**——禁传 OVERWRITE
     * （posix-rename 原子覆盖扩展，传了即静默覆盖同名目标，红线）。javap 实证 sshj 0.41.2
     * 两参 rename 即空集委托，此处显式三参空集让红线在代码可见。OpenSSH 对已存在目标回
     * FAILURE；本层不强制预检（简报口径：调用侧已有 statExistence 预检职责，异常透传）。
     */
    suspend fun rename(source: SourceEntity, fromPath: String, toPath: String): Result<Unit> =
        writeOp(source) { sftp ->
            sftp.rename(
                SftpPaths.remotePath(source.shareOrPath, fromPath),
                SftpPaths.remotePath(source.shareOrPath, toPath),
                EnumSet.noneOf(net.schmizz.sshj.sftp.RenameFlags::class.java),
            )
        }

    /**
     * 删除：文件 rm；目录**客户端递归**（sshj rmdir 只删空目录）——单条目动作由
     * [deletePlanOf] 纯函数裁决：**SYMLINK 一律 unlink 绝不下钻**（防环/防误删链外内容），
     * DIRECTORY 下钻，其余 rm；最后 rmdir 本层。
     * 类型取自 ls 条目 attrs（SSH_FXP_READDIR = lstat 语义不跟随，symlink 显 SYMLINK，
     * 不会把「指向目录的软链」误判成目录）。
     */
    suspend fun delete(source: SourceEntity, path: String, isDir: Boolean): Result<Unit> =
        writeOp(source) { sftp ->
            val remote = SftpPaths.remotePath(source.shareOrPath, path)
            if (isDir) deleteDirRecursive(sftp, remote) else sftp.rm(remote)
        }

    /**
     * 新建目录：statExistence 预检拒同名（javap 实证 sshj 0.41.2：NO_SUCH_FILE 返 null、
     * 其余 SFTPException 透传）——预检作快速反馈，服务器端同名为最终裁决。
     */
    suspend fun mkdir(source: SourceEntity, dirPath: String): Result<Unit> =
        writeOp(source) { sftp ->
            val remote = SftpPaths.remotePath(source.shareOrPath, dirPath)
            if (sftp.statExistence(remote) != null) {
                throw com.novax.app.data.fileops.NvNameCollisionException("SFTP mkdir target exists")
            }
            sftp.mkdir(remote)
        }

    /**
     * rename/move 的调用侧同名预检通道（收藏页与NAS文件管理 T2-P2-1 移交项，T4 接线）：
     * OpenSSH 对已存在目标的裸 rename 回 FAILURE（无独立状态码）——服务器端裁决无法
     * 结构化升格为「同名」文案（NvFileOpsPolicy 口径：FAILURE 保持 GENERIC），调用侧
     * 预检命中即抛 [com.novax.app.data.fileops.NvNameCollisionException] 短路出同名文案。
     * 返回目标是否已存在；stat 本身失败（断连等）返 false 保守放行——服务器端裸 rename
     * 拒同名是硬保障，预检只作快速反馈（设计 §5.1，绝不因预检失败阻断合法写）。
     */
    suspend fun targetExists(source: SourceEntity, path: String): Boolean = withContext(io) {
        runCatching {
            ensureConnected(source).sftp.statExistence(SftpPaths.remotePath(source.shareOrPath, path)) != null
        }.onFailure { e ->
            if (e is CancellationException) throw e
            // 隐私红线：异常 message 可能含远程路径，出口过脱敏
            Log.w("NvSftp", NvPrivacyRedactor.redactText("statExistence precheck failed (allowing write): ${e.message}", null))
        }.getOrDefault(false)
    }

    private fun deleteDirRecursive(sftp: SFTPClient, dir: String) {
        for (info in sftp.ls(dir)) {
            if (info.name == "." || info.name == "..") continue
            when (deletePlanOf(info.attributes.type)) {
                SftpDeletePlan.RECURSE_DIR -> deleteDirRecursive(sftp, info.path)
                SftpDeletePlan.UNLINK_SYMLINK, SftpDeletePlan.REMOVE -> sftp.rm(info.path)
            }
        }
        sftp.rmdir(dir)
    }

    /**
     * 写操作骨架：断线驱逐重试一次（对齐 list/openRead 的 isConnectionDeath 自愈口径；
     * 业务失败不驱逐——重连同样结果）+ Result 包装（mapToIo 保 cause / 取消透传）。
     */
    private suspend fun writeOp(source: SourceEntity, block: (SFTPClient) -> Unit): Result<Unit> =
        withContext(io) {
            runCatching {
                try {
                    block(ensureConnected(source).sftp)
                } catch (e: Exception) {
                    if (e is CancellationException || !isConnectionDeath(e)) throw e
                    evictEntry(source)
                    // 隐私红线（对齐 openRead 同款）：异常 message 可能含远程路径，出口过脱敏
                    Log.w(
                        "NvSftp",
                        NvPrivacyRedactor.redactText("write hit dead link, evicted+retry: ${e.message}", null),
                    )
                    block(ensureConnected(source).sftp)
                }
                Unit
            }.recoverCatching { e -> throw mapToIo(e, "write ${source.nickname}") }
        }

    /** 关闭全部缓存连接（App 退出 / 源删除时调用）；SFTPClient.close 只关子系统通道，随 disconnect 一并回收 */
    fun closeAll() {
        val entries = pool.values.toList()
        pool.clear()
        entries.forEach { entry ->
            closeExecutor.execute {
                runCatching { entry.sftp.close() }
                runCatching { entry.ssh.disconnect() }
            }
        }
    }

    /**
     * 编辑保存时驱逐（NvSourceRepository.evictSftpConnections 转发）：按池键**前缀**（不含
     * 口令哈希——改密后旧键也能命中）移除匹配连接并后台关闭。**不动 known-hosts 指纹**——
     * 2026-11-01 机构整改 spec §1：连接清理与信任重置解耦，改昵称/口令/根路径乃至 host 都
     * 不得静默重置 SSH 信任；旧 host 指纹行残留无害（不连不用，改回免重钉）。
     */
    fun evictConnections(source: SourceEntity) {
        val prefix = poolPrefixOf(source)
        pool.keys.filter { it.startsWith(prefix) }.forEach { key ->
            pool.remove(key)?.let { dead -> closeEntryAsync(dead) }
        }
    }

    /**
     * 源删除时驱逐并重置信任（NvSourceRepository.resetSftpTrust 转发，原名 evictFor 更名——
     * 方法名必须体现「会改安全信任状态」，机构整改 §3.2）：= [evictConnections] + 删该
     * host:port 指纹行。「删除源重新添加」即重置 TOFU（唯一重置路径，见类 kdoc）。
     */
    fun evictConnectionsAndTrust(source: SourceEntity) {
        evictConnections(source)
        knownHostsStore?.remove(source.host.trim(), portOf(source))
    }

    /** 该源 host:port 是否已有 TOFU 信任记录（首连钉扎提示用，spec §1.2-5）；未初始化=false */
    fun isHostTrusted(source: SourceEntity): Boolean =
        knownHostsStore?.get(source.host.trim(), portOf(source)) != null

    // ---------- 连接管理 ----------

    /**
     * 取活条目，死/缺则建（compute 原子段：并发首开只建一条连接，败者直接复用胜者条目，
     * 不会像各自 putIfAbsent 那样泄漏没人 close 的 socket）。探活 = TCP 连在且 SSH 传输层在跑。
     */
    private fun ensureConnected(source: SourceEntity): PooledEntry {
        val key = keyOf(source)
        pool[key]?.let { if (isAlive(it)) return it }
        return pool.compute(key) { _, existing ->
            if (existing != null && isAlive(existing)) {
                existing
            } else {
                existing?.let { dead -> closeEntryAsync(dead) }   // 探活失败：旧条目后台关闭
                createEntry(source)
            }
        }!!
    }

    private fun isAlive(entry: PooledEntry): Boolean =
        entry.ssh.isConnected && entry.ssh.transport.isRunning

    /** H-1：按当前源池键精确驱逐（evictConnections 的单键版：不动指纹，只杀连接） */
    private fun evictEntry(source: SourceEntity) {
        pool.remove(keyOf(source))?.let { dead -> closeEntryAsync(dead) }
    }

    /**
     * H-1（2026-10-18 发布终审）：判定「连接已死」类异常——半开 TCP 上探活探不出，
     * 只有真发请求时才以这些形态炸出。TransportException/ConnectionException=sshj 传输层
     * 死亡；SocketException/EOFException=底层 socket 断裂（reset/broken pipe/对端关闭）。
     * 刻意不判死：SocketTimeoutException（读超时是慢/抖，驱逐重连救不了还会白白重建）、
     * SFTPException（路径不存在/权限拒绝等业务失败）、认证异常——重连同样结果。
     */
    internal fun isConnectionDeath(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            when (t) {
                is net.schmizz.sshj.transport.TransportException,
                is net.schmizz.sshj.connection.ConnectionException,
                is java.net.SocketException,
                is java.io.EOFException,
                -> return true
                else -> {
                    t = t.cause
                    depth++
                }
            }
        }
        return false
    }

    /** 建链：connect → authPassword → newSFTPClient；中途失败把已建资源关干净再抛 */
    private fun createEntry(source: SourceEntity): PooledEntry {
        val user = source.username.trim()
        val ssh = SSHClient()
        // E2-2（发版审查）：known-hosts 未初始化一律拒绝建链，不再回落 accept-all
        // （任意主机密钥放行）校验器。attach 已前移到 NvApp.onCreate（先于一切
        // repository()），此分支仅剩防御意义。
        val store = requireNotNull(knownHostsStore) {
            "SFTP known-hosts 未初始化（NvGraph.attach 未执行），拒绝以 accept-all 建链"
        }
        // sshj 不带默认 verifier（0.38.0 字节码核实），TOFU 校验器是唯一守门者
        ssh.addHostKeyVerifier(TofuHostKeyVerifier(store, source.host.trim(), portOf(source)))
        ssh.setConnectTimeout(10_000)
        ssh.setTimeout(15_000)   // socket 读超时（对齐 SMB SoTimeout 量级）
        // 60s 心跳（sshj keepalive 线程，connect 时见间隔>0 才启动）：防 NAT/防火墙把空闲连接静默掐掉
        ssh.connection.keepAlive.setKeepAliveInterval(60)
        try {
            ssh.connect(source.host.trim(), portOf(source))
            if (user.isNotEmpty()) {
                ssh.authPassword(user, com.novax.app.data.NvSecrets.decrypt(source.password))
            }
            return PooledEntry(ssh, ssh.newSFTPClient())
        } catch (e: Exception) {
            runCatching { ssh.disconnect() }
            throw e
        }
    }

    private fun closeEntryAsync(entry: PooledEntry) {
        closeExecutor.execute {
            runCatching { entry.sftp.close() }
            runCatching { entry.ssh.disconnect() }
        }
    }

    private fun mapToIo(e: Throwable?, what: String): IOException = when (e) {
        null -> IOException(what)
        // 取消透传：协程取消不得降级成 IOException（connect/list 的 recoverCatching 与阻塞路径共用本映射）
        is CancellationException -> throw e
        is IOException -> e
        else -> IOException("$what: ${e.message}", e)
    }

    private fun portOf(source: SourceEntity): Int =
        if (source.port in 1..65535) source.port else DEFAULT_PORT

    companion object {
        const val DEFAULT_PORT = 22

        /**
         * SFTP 单次 READ 的请求长度上限 256KB：SFTP READ 响应受服务端消息上限约束
         * （OpenSSH sftp-server 消息上限 256KB，更老实现 64KB；请求里的 length 只是 uint32
         * 字段，规范服务端自行截短应答——但个别 NAS 实现对超长请求直接断连）。256KB 下
         * SmbRandomReadStream 块 = 256KB，每块 1~2 次往返，千兆局域网吞吐仍然打满，
         * 兼容性风险最小（sshj 自家下载管线同样是「短读自适应」思路）。
         */
        const val SFTP_MAX_READ_BYTES = 256 * 1024
    }
}

/**
 * RemoteResourceInfo → 统一 NvFileEntry 映射（纯函数，可单测；SftpClient.list 委托至此）。
 * mtime：sshj getMtime 为 epoch **秒** → 毫秒（*1000）；服务器未回该标志时为 0（源不可提供时 0 的统一契约）。
 * 目录条目：路径带尾 "/"、size 恒 0（对齐 SMB/WebDAV/本地三路映射口径）。
 */
internal object SftpEntries {
    fun toEntry(dirPath: String, info: net.schmizz.sshj.sftp.RemoteResourceInfo): NvFileEntry {
        val isDir = info.isDirectory()   // isXxx() 用方法调用（Kotlin 对 boolean is-getter 不一定映射属性语法）
        return NvFileEntry(
            name = info.name,
            path = NvPaths.join(dirPath, info.name) + if (isDir) NvPaths.SEPARATOR else "",
            isDir = isDir,
            size = if (isDir) 0L else info.attributes.size,
            lastModified = info.attributes.mtime * 1000L,
        )
    }
}

/** 递归删除时单条目的动作（[deletePlanOf] 的产出；SftpClient.delete 目录分支消费） */
internal enum class SftpDeletePlan {
    /** symlink：仅 unlink 本身，绝不下钻（防环/防误删链外内容——红线锚点） */
    UNLINK_SYMLINK,

    /** 真目录：下钻递归 */
    RECURSE_DIR,

    /** 其余（普通文件/设备/未知）：rm */
    REMOVE,
}

/**
 * ls 条目类型 → 删除动作（纯函数，JVM 单测锚定，2026-11-30 设计 §5.1）：
 * **SYMLINK → UNLINK_SYMLINK（绝不出 RECURSE_DIR）**、DIRECTORY → RECURSE_DIR、
 * 其余 → REMOVE。wire 级递归行为挂账 T8 冒烟（sftp smoke server），本函数钉死
 * 「symlink 不下钻」这条安全语义本身。
 */
internal fun deletePlanOf(type: net.schmizz.sshj.sftp.FileMode.Type): SftpDeletePlan = when (type) {
    net.schmizz.sshj.sftp.FileMode.Type.SYMLINK -> SftpDeletePlan.UNLINK_SYMLINK
    net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY -> SftpDeletePlan.RECURSE_DIR
    else -> SftpDeletePlan.REMOVE
}
