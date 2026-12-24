package com.novax.app.data.diag

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.NvRoboDataStoreDrain
import com.novax.app.NvRobolectricSingletonReset
import com.novax.app.data.NvCrashLog
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.MediaItemEntity
import com.novax.app.data.db.MediaKind
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.db.WatchHistoryEntity
import com.novax.app.novaxUiPrefs
import com.novax.app.player.KEY_CONTROL_STYLE
import com.novax.app.player.playerPrefsStore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * 诊断采集端到端（2026-12-24「导出诊断日志」，真 Room + 真 DataStore + 真崩溃文件）：
 * 环境（源/媒体条目/历史/收藏/设置键）里埋满唯一标记——昵称 SECRET-NICK、主机 192.168.1.50、
 * 路径 /private/movies/a.mp4、TMDB 密钥、键名带 URL 的软路由记忆、键名带源 id 的上次目录——
 * 断言采集 → 组装出的导出文本里这些标记一个都不出现，且计数真实准确。
 *
 * 收尾两件套（仓内惯例）：NvRoboDataStoreDrain 排空 DataStore 在途写入（防楔死后续用例类）、
 * NvRobolectricSingletonReset 复位 MediaDb 单例（防前序用例库行污染精确计数断言）。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class NvDiagCollectorRobolectricTest {

    private lateinit var app: Context

    @Before
    fun reset() {
        app = ApplicationProvider.getApplicationContext()
        NvRobolectricSingletonReset.resetDbAndPrivacy()
    }

    @After
    fun tearDown() {
        NvRobolectricSingletonReset.resetDbAndPrivacy()
        NvRoboDataStoreDrain.drain(app)
    }

    @Test
    fun `环境埋满唯一标记_导出文本一个都不出现且计数准确`() = runBlocking {
        // ---- 埋标记：两个源（SMB 带真实形态的昵称/主机/账号 + LOCAL 带本机路径） ----
        val dao = MediaDb.get(app).sourceDao()
        val smbId = dao.insert(
            SourceEntity(
                type = SourceType.SMB,
                nickname = "SECRET-NICK",
                host = "192.168.1.50",
                port = 445,
                username = "SECRET-USER",
                password = "SECRET-PASS",
                shareOrPath = "SECRET-SHARE",
            ),
        )
        dao.insert(SourceEntity(type = SourceType.LOCAL, nickname = "SECRET-LOCALNICK", shareOrPath = "/private/movies"))
        // 媒体条目 / 观看历史 / 收藏，路径全用同一标记路径
        MediaDb.get(app).mediaItemDao().upsertAll(
            listOf(
                MediaItemEntity(
                    sourceId = smbId,
                    path = "/private/movies/a.mp4",
                    name = "SECRET-NAME",
                    nameLower = "secret-name",
                    sizeBytes = 1L,
                    mtimeMs = 1L,
                    kind = MediaKind.MOVIE,
                    addedAt = 1L,
                ),
            ),
        )
        MediaDb.get(app).watchHistoryDao().insert(
            WatchHistoryEntity(
                sourceId = smbId,
                sourceType = "SMB",
                path = "/private/movies/a.mp4",
                title = "SECRET-TITLE",
                kind = "MOVIE",
                positionMs = 1L,
                durationMs = 2L,
                watchedAt = 1L,
            ),
        )
        MediaDb.get(app).favoriteDao().insert(
            FavoriteEntity(sourceId = smbId, path = "/private/movies/a.mp4", title = "SECRET-FAV", kind = "MOVIE", addedAt = 1L),
        )
        // DataStore：键名带 URL 的软路由记忆（不导）、TMDB 密钥（不导）、键名带源 id 的上次目录（不导）、
        // 一个白名单内的正常设置（导）
        app.playerPrefsStore.edit {
            it[stringPreferencesKey("novax_softroute_http://192.168.1.50:5005/dav")] = "dolby_vision"
            it[stringPreferencesKey("novax_tmdb_api_key")] = "SECRET-TMDB"
            it[KEY_CONTROL_STYLE] = "minimal"
        }
        app.novaxUiPrefs.edit {
            it[stringPreferencesKey("files_last_dir_7")] = "/private/movies"
        }
        // 缩略图缓存两个文件 + 最近崩溃日志（message 里埋 URL 与路径标记）
        val thumbs = File(app.cacheDir, "thumbs").apply { mkdirs() }
        File(thumbs, "x1.jpg").writeBytes(byteArrayOf(1))
        File(thumbs, "x2.jpg").writeBytes(byteArrayOf(2))
        NvCrashLog.dir(app).apply { mkdirs() }
        File(NvCrashLog.dir(app), "crash-20261224-120000.txt").writeText(
            listOf(
                "time=2026-12-24 12:00:00",
                "thread=main",
                "app=NovaX debug",
                "",
                "java.lang.RuntimeException: SECRET-URL http://192.168.1.50:5005/dav SECRET-PATH /private/movies/a.mp4",
                "\tat com.example.Foo.bar(Foo.java:12)",
            ).joinToString("\n"),
        )

        // ---- 采集 + 组装 + 导出 ----
        val text = NvDiagReport.build(NvDiagCollector.collect(app))
        val exported = NvDiagCollector.export(app)

        // ---- 隐私红线：埋进去的标记一个都不许出现 ----
        val markers = listOf(
            "SECRET-NICK", "SECRET-LOCALNICK", "SECRET-USER", "SECRET-PASS", "SECRET-SHARE",
            "SECRET-TMDB", "SECRET-TITLE", "SECRET-FAV", "SECRET-NAME", "SECRET-URL", "SECRET-PATH",
            "192.168.1.50", "/private/movies", "a.mp4", "secret-name",
            "softroute", "files_last_dir", "novax_tmdb_api_key",
        )
        for (marker in markers) {
            assertFalse("导出文本不应出现标记：$marker", text.contains(marker))
            assertFalse("落盘文件不应出现标记：$marker", exported.readText().contains(marker))
        }
        // 崩溃段只要类名 + 时间，堆栈帧也不进导出
        assertFalse(text.contains("at com.example"))

        // ---- 计数与白名单设置：真实值要对得上 ----
        assertTrue(text.contains("sources_smb=1\n"))
        assertTrue(text.contains("sources_local=1\n"))
        assertTrue(text.contains("sources_webdav=0\n"))
        assertTrue(text.contains("media_items=1\n"))
        assertTrue(text.contains("watch_history=1\n"))
        assertTrue(text.contains("favorites=1\n"))
        assertTrue(text.contains("thumb_cache_files=2\n"))
        assertTrue(
            "cache_bytes 应大于 0",
            text.lineSequence().any {
                it.startsWith("cache_bytes=") && ((it.substringAfter("=").toLongOrNull() ?: 0L) > 0L)
            },
        )
        assertTrue(text.contains("novax_control_style=minimal\n"))
        assertTrue(text.contains("exception=java.lang.RuntimeException\n"))
        assertTrue(text.contains("time=2026-12-24 12:00:00\n"))

        // ---- 导出文件落在 cacheDir 自己的子目录 ----
        assertEquals("diagnostics", exported.parentFile?.name)
        assertTrue(exported.name.startsWith("novax-diagnostics-") && exported.name.endsWith(".txt"))
        Unit
    }
}
