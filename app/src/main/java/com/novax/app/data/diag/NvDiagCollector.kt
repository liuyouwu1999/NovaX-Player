package com.novax.app.data.diag

import android.content.Context
import android.os.Build
import com.novax.app.BuildConfig
import com.novax.app.data.NvCrashLog
import com.novax.app.data.NvGraph
import com.novax.app.data.db.SourceType
import com.novax.app.novaxUiPrefs
import com.novax.app.player.playerPrefsStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 诊断采集（2026-12-24「导出诊断日志」）：Android 侧把 DataStore / Room / 缓存目录 / 崩溃
 * 文件读成 [NvDiagSnapshot]，全部在 [Dispatchers.IO] 上跑；文本组装在 [NvDiagReport]（纯函数）。
 *
 * 隐私红线（采集端第一道防线）：进快照的只有计数、开关值、档位名——
 * - 设置项读**全部**键原样装盒交给报告层，白名单外的键（含键名带源 id/URL 的动态键、
 *   TMDB 密钥）由 NvDiagReport 整条丢弃——这里不做截断，口径集中在报告层一处；
 * - 源表只按 [SourceType] 计数，昵称/主机/端口/账号/共享名根本不进内存快照；
 * - 崩溃日志只取异常类名 + 时间（NvDiagCrashParse），message/堆栈不出解析器；
 * - novax_settings（FilesViewModel 私有委托，二次声明同名 DataStore 会崩）与隐私锁 nvp_*
 *   （含 PIN 密文）两个文件整文件不读。
 *
 * 导出文件落 cacheDir/diagnostics/（FileProvider file_provider_paths.xml 的 cache-path="."
 * 已覆盖），每次导出只留最新一份——都是可再生的临时文件，不占存储。
 */
object NvDiagCollector {

    /** 导出子目录（cacheDir 下自己的地盘） */
    private const val EXPORT_DIR = "diagnostics"

    /** 缩略图缓存目录名（与 ThumbCache.thumbsDir 同源：cacheDir/thumbs；这里只数文件不建目录） */
    private const val THUMBS_DIR = "thumbs"

    /** 采集快照（IO 线程；采集失败由调用方 runCatching 兜） */
    suspend fun collect(context: Context): NvDiagSnapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else @Suppress("DEPRECATION") pkg.versionCode.toLong()

        NvDiagSnapshot(
            generatedAtMs = System.currentTimeMillis(),
            versionName = pkg.versionName ?: "unknown",
            versionCode = versionCode,
            applicationId = app.packageName,
            debugBuild = BuildConfig.DEBUG,
            deviceModel = Build.MODEL ?: "",
            androidRelease = Build.VERSION.RELEASE ?: "",
            sdkInt = Build.VERSION.SDK_INT,
            settings = readPrefs(app),
            sourceCounts = readSourceCounts(app),
            mediaItemCount = runCatching { NvGraph.mediaItemDao(app).count() }.getOrDefault(0),
            // 计数全部走既有 DAO 方法（不为导出给 DAO 加查询：测试夹具 FakeDao 实现接口会连坐）：
            // 历史条数 = COUNT(*) Flow 首值；收藏条数 = 全表行数（收藏量级小，一次取回无压力）
            historyCount = runCatching { NvGraph.historyDao(app).observeCount().first() }.getOrDefault(0),
            favoriteCount = runCatching { NvGraph.favoriteDao(app).observeAll().first().size }.getOrDefault(0),
            thumbCacheFiles = countThumbs(app),
            cacheBytes = cacheBytes(app),
            lastCrash = readLastCrash(app),
        )
    }

    /** 生成导出文件并返回（写前清掉旧导出；失败抛给调用方 Toast） */
    suspend fun export(context: Context): File = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val text = NvDiagReport.build(collect(app))
        val dir = File(app.cacheDir, EXPORT_DIR)
        if (!dir.isDirectory) dir.mkdirs()
        dir.listFiles()?.forEach { runCatching { it.delete() } } // 旧导出可再生成，只留最新一份
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        File(dir, "novax-diagnostics-$stamp.txt").apply { writeText(text) }
    }

    /**
     * 两个可安全访问的设置 DataStore（novax_player_prefs / novax_ui_prefs）全部键装盒；
     * 类型分诊，未知类型直接丢弃（fail-closed）。novax_settings 与 nvp_* 整文件不读（类注释）。
     */
    private suspend fun readPrefs(context: Context): List<NvDiagPref> {
        val out = mutableListOf<NvDiagPref>()
        val snapshots = listOf(
            runCatching { context.playerPrefsStore.data.first() }.getOrNull(),
            runCatching { context.novaxUiPrefs.data.first() }.getOrNull(),
        )
        for (prefs in snapshots) {
            if (prefs == null) continue // 单个文件读坏不拖垮整份导出
            for ((key, value) in prefs.asMap()) {
                val boxed = when (value) {
                    is Boolean -> NvDiagPrefValue.Bool(value)
                    is Int -> NvDiagPrefValue.Num(value.toLong())
                    is Long -> NvDiagPrefValue.Num(value)
                    is Float -> NvDiagPrefValue.Dec(value)
                    is Double -> NvDiagPrefValue.Dec(value.toFloat())
                    is String -> NvDiagPrefValue.Str(value)
                    is Set<*> -> NvDiagPrefValue.StrSet(value.size) // 集合内容不出门，只给条数
                    else -> null
                }
                if (boxed != null) out.add(NvDiagPref(key.name, boxed))
            }
        }
        return out
    }

    /** 源只按类型计数（getAll 会带出昵称/主机，但计数完即弃，不进快照） */
    private suspend fun readSourceCounts(context: Context): Map<SourceType, Int> {
        val counts = SourceType.entries.associateWith { 0 }.toMutableMap()
        runCatching { NvGraph.sourceDao(context).getAll() }.getOrNull()
            ?.forEach { counts[it.type] = (counts[it.type] ?: 0) + 1 }
        return counts
    }

    private fun countThumbs(context: Context): Int =
        runCatching {
            File(context.cacheDir, THUMBS_DIR).listFiles()?.count { it.isFile } ?: 0
        }.getOrDefault(0)

    private fun cacheBytes(context: Context): Long =
        runCatching {
            context.cacheDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)

    /** 最近崩溃：解析器只吐类名 + 时间；时间行缺失回退文件 mtime */
    private fun readLastCrash(context: Context): NvDiagLastCrash? {
        val file = NvCrashLog.latest(context) ?: return null
        val parsed = runCatching { NvDiagCrashParse.parse(file.readText()) }.getOrNull() ?: return null
        if (parsed.time != null) return parsed
        val fallback = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(file.lastModified()))
        return parsed.copy(time = fallback)
    }
}
