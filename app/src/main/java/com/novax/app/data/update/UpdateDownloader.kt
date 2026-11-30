package com.novax.app.data.update

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.datastore.preferences.core.edit
import com.novax.app.R
import com.novax.app.novaxUiPrefs
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** DownloadManager 状态快照（status 取平台 DownloadManager.STATUS_* 常量） */
data class UpdateDmState(
    val status: Int,
    val bytesSoFar: Long,
    val totalBytes: Long,
    val localPath: String?,
    /** DownloadManager.COLUMN_REASON：PAUSED 时的暂停原因码——换源判定据此区分「等重试」与「等网络」 */
    val reason: Int = 0,
)

/**
 * spec §2.5：`update/` 目录清理策略——只保留两类，其余一律删：
 * ① 活动下载的目标文件（状态 ∈ PENDING/RUNNING/PAUSED）；
 * ② 已下载完成的待装包，且 pendingVersion 比 currentVersion 新
 *    （判空先于比较：pendingVersion=null 一律不留）。
 */
object UpdateCleanupPolicy {

    fun shouldDelete(
        fileName: String,
        active: Triple<Long, Int, String?>?,
        pendingVersion: String?,
        currentVersion: String,
        completedPendingFile: String?,
    ): Boolean {
        // 保留①：活动下载目标文件（pending/running/paused；successful/failed 不在此列，交②或删）
        if (active != null && active.third == fileName && active.second in ACTIVE_KEEP_STATUSES) {
            return false
        }
        // 保留②：待装包且目标版本更新（判空先于比较）
        if (completedPendingFile == fileName &&
            pendingVersion != null &&
            NvVersionCompare.compare(currentVersion, pendingVersion) < 0
        ) {
            return false
        }
        return true
    }

    private val ACTIVE_KEEP_STATUSES = intArrayOf(
        DownloadManager.STATUS_PENDING,
        DownloadManager.STATUS_RUNNING,
        DownloadManager.STATUS_PAUSED,
    )
}

/**
 * spec §2.5：系统 DownloadManager 薄壳——enqueue/query/cancel/清理/安装意图。
 * 仅做编排，不做业务判断（是否可装、校验等在 Task 9）。
 */
// 2026-11-10 审计 E3（spec C-1）：open 仅为测试缝——UpdateViewModel 状态机测试注入 fake
//（UpdateViewModelStateMachineTest），生产行为零变化
open class UpdateDownloader(private val context: Context) {

    // 清持久化键是 DataStore 挂起写：文件删除在调用线程同步完成，键清理后台 fire-and-forget
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun dm(): DownloadManager =
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    /**
     * 入队下载。[source] = 下载源前缀（空=官方直连，见 [UpdateDownloadSources]）；[sourceIndex] 决定落盘名。
     * 落盘名各源互异：取消下载后旧下载线程收尾时会再删一次同路径文件，同名会让新下载的文件被误删
     * （spec 2026-11-24 §4.3），成功后再由 [completedFile] 改名归位。
     * 入队前防御性删除本次落盘残留与旧待装包残留（断点/损坏旧包不干扰本次下载）。
     */
    open fun enqueue(
        asset: NvReleaseAsset,
        versionName: String,
        source: String = "",
        sourceIndex: Int = 0,
    ): Long {
        val base = context.getExternalFilesDir(null)
        File(base, "$DIR/${asset.name}").delete()
        val attemptName = UpdateDownloadSources.attemptFileName(asset.name, sourceIndex)
        File(base, "$DIR/$attemptName").delete()
        val req = DownloadManager.Request(UpdateDownloadSources.urlFor(source, asset.url).toUri())
            // 显式 UA：系统下载器默认 UA 带机型与构建号，镜像与官方服务器都不必看到（spec §4.6）
            .addRequestHeader("User-Agent", USER_AGENT)
            .setMimeType("application/vnd.android.package-archive")
            .setTitle(context.getString(R.string.update_dl_notif_title))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, null, "$DIR/$attemptName")
        return dm().enqueue(req)
    }

    /** 按 id 查状态；查无（记录已被删/刚入队未落库）返回 null */
    open fun query(id: Long): UpdateDmState? {
        dm().query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return null
            val localUri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
            // reason 属非关键列：个别 ROM 取不到时按 0（未知暂停，不触发换源），不让轮询整体失败
            val reasonCol = c.getColumnIndex(DownloadManager.COLUMN_REASON)
            return UpdateDmState(
                status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                bytesSoFar = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                totalBytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                localPath = localUri?.let { Uri.parse(it).path },
                reason = if (reasonCol >= 0) c.getInt(reasonCol) else 0,
            )
        }
    }

    open fun cancel(id: Long) {
        dm().remove(id)
    }

    open fun fileOf(state: UpdateDmState): File? = state.localPath?.let { File(it) }

    /**
     * 下载完成后的待校验文件：把本次尝试文件（update/<资产名>.s<源下标>）改名为资产原名。
     * 可重入——进程重启后重入时本次文件已归位（不在）、原名文件已在 → 直接返回原名文件。
     * 两者皆无（或改名失败）→ null，调用方按校验失败处理（宁可不装）。
     */
    open fun completedFile(state: UpdateDmState, assetName: String): File? {
        val attempt = fileOf(state)?.takeIf { it.parentFile != null } ?: return null
        val canonical = File(attempt.parentFile, assetName)
        if (attempt.name == assetName) return attempt
        if (!attempt.exists()) return canonical.takeIf { it.exists() }
        canonical.delete()
        return if (attempt.renameTo(canonical)) canonical else null
    }

    /**
     * spec §2.5：`update/` 目录逐文件套清理策略，true 即删；
     * 发现 pendingVersion ≤ currentVersion（含 null=无待装）时同时清持久化键
     * （明文「删除文件并清持久化键」：download_id / pending_version / download_source 不留陈账）。
     */
    open fun cleanup(pendingVersion: String?, currentVersion: String, activeId: Long?) {
        // active 现场 query 折成 Triple(id, status, 目标文件名)——策略按文件名比对
        val active = activeId?.let { id ->
            query(id)?.let { s -> Triple(id, s.status, s.localPath?.substringAfterLast('/')) }
        }
        val files = File(context.getExternalFilesDir(null), DIR).listFiles().orEmpty()
        for (f in files) {
            if (UpdateCleanupPolicy.shouldDelete(
                    fileName = f.name,
                    active = active,
                    pendingVersion = pendingVersion,
                    currentVersion = currentVersion,
                    completedPendingFile = f.name,
                )
            ) {
                f.delete()
            }
        }
        if (pendingVersion == null || NvVersionCompare.compare(currentVersion, pendingVersion) >= 0) {
            scope.launch {
                // 清键失败不致命（下次 cleanup 会再试）：DataStore 磁盘 I/O 异常静默兜底，
                // 不让未捕获异常沿协程默认处理器崩掉进程（cleanup 挂在检查/安装两条用户路径上）
                runCatching {
                    context.novaxUiPrefs.edit {
                        it.remove(KEY_UPDATE_DOWNLOAD_ID)
                        it.remove(KEY_UPDATE_PENDING_VERSION)
                        it.remove(KEY_UPDATE_DOWNLOAD_SOURCE)
                    }
                }
            }
        }
    }

    /** 应用内安装意图：FileProvider content URI + 授权读 + 新任务栈 */
    open fun installIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private companion object {
        const val DIR = "update"

        /** 更新包请求的 UA：不带机型/构建号/版本号（见 [enqueue]） */
        const val USER_AGENT = "NovaX-Player"
    }
}
