package com.novax.app.data.diag

import com.novax.app.data.db.SourceType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 诊断文本组装纯函数用例（2026-12-24「导出诊断日志」）：
 * - 设置值口径：布尔/整数/浮点/已知档位原样，未知字符串 <other>，白名单外键整条丢弃；
 * - 段落顺序固定（[app] → [device] → [settings] → [stats] → [last_crash]）；
 * - 无崩溃记录时 last_crash 段整体不出现；
 * - 全量假数据样本逐字断言（README/汇报引用的样例即本用例产物）。
 */
class NvDiagReportTest {

    /** 2026-12-24T00:00:00Z（本用例固定假时间；generated 行随宿主时区渲染，期望值同式计算） */
    private val generatedAtMs = 1798070400000L

    private fun snapshot(settings: List<NvDiagPref>, lastCrash: NvDiagLastCrash? = null) = NvDiagSnapshot(
        generatedAtMs = generatedAtMs,
        versionName = "1.0.0.27",
        versionCode = 2026120801L,
        applicationId = "com.novax.app",
        debugBuild = false,
        deviceModel = "Example Phone X1",
        androidRelease = "14",
        sdkInt = 34,
        settings = settings,
        sourceCounts = mapOf(SourceType.SMB to 1, SourceType.WEBDAV to 2),
        mediaItemCount = 321,
        historyCount = 87,
        favoriteCount = 12,
        thumbCacheFiles = 118,
        cacheBytes = 48231000L,
        lastCrash = lastCrash,
    )

    // ---------- 全量样本（逐字） ----------

    @Test
    fun `假数据全量样本逐字一致`() {
        val text = NvDiagReport.build(
            snapshot(
                settings = listOf(
                    NvDiagPref("novax_left_slowmo", NvDiagPrefValue.Bool(true)),
                    NvDiagPref("novax_double_tap_seek_seconds", NvDiagPrefValue.Num(15)),
                    NvDiagPref("novax_control_style", NvDiagPrefValue.Str("minimal")),
                    NvDiagPref("novax_playback_last_speed", NvDiagPrefValue.Dec(2.5f)),
                    NvDiagPref("novax_buffer_level", NvDiagPrefValue.Str("medium")),
                    NvDiagPref("novax_subtitle_languages", NvDiagPrefValue.Str("zh,en")),
                    NvDiagPref("novax_subtitle_delay_ms", NvDiagPrefValue.Num(0)),
                    NvDiagPref("novax_update_skipped_tag", NvDiagPrefValue.Str("v1.0.0.25")),
                ),
                lastCrash = NvDiagLastCrash("java.lang.IllegalStateException", "2026-12-23 21:08:44"),
            ),
        )
        val generated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(generatedAtMs))
        val expected =
            listOf(
                "NovaX diagnostics",
                "generated=$generated",
                "",
                "[app]",
                "versionName=1.0.0.27",
                "versionCode=2026120801",
                "applicationId=com.novax.app",
                "debugBuild=false",
                "",
                "[device]",
                "model=Example Phone X1",
                "androidVersion=14",
                "sdkInt=34",
                "",
                "[settings]",
                "novax_left_slowmo=true",
                "novax_double_tap_seek_seconds=15",
                "novax_control_style=minimal",
                "novax_playback_last_speed=2.5",
                "novax_buffer_level=medium",
                "novax_subtitle_languages=<other>",
                "novax_subtitle_delay_ms=0",
                "novax_update_skipped_tag=v1.0.0.25",
                "",
                "[stats]",
                "sources_smb=1",
                "sources_webdav=2",
                "sources_sftp=0",
                "sources_local=0",
                "sources_jellyfin=0",
                "media_items=321",
                "watch_history=87",
                "favorites=12",
                "thumb_cache_files=118",
                "cache_bytes=48231000",
                "",
                "[last_crash]",
                "time=2026-12-23 21:08:44",
                "exception=java.lang.IllegalStateException",
            ).joinToString("\n") + "\n"
        assertEquals(expected, text)
    }

    // ---------- 设置值口径 ----------

    @Test
    fun `布尔整数浮点已知档位原样输出`() {
        val text = NvDiagReport.build(
            snapshot(
                settings = listOf(
                    NvDiagPref("novax_precise_seek", NvDiagPrefValue.Bool(false)),
                    NvDiagPref("novax_swipe_full_percent", NvDiagPrefValue.Num(10)),
                    NvDiagPref("novax_subtitle_offset_step", NvDiagPrefValue.Dec(0.5f)),
                    NvDiagPref("novax_decoder_priority", NvDiagPrefValue.Str("sw_first")),
                    NvDiagPref("novax_ui_lib_sort", NvDiagPrefValue.Str("SIZE")),
                    NvDiagPref("novax_update_pending_version", NvDiagPrefValue.Str("v1.0.0.27")),
                ),
            ),
        )
        assertTrue(text.contains("novax_precise_seek=false\n"))
        assertTrue(text.contains("novax_swipe_full_percent=10\n"))
        assertTrue(text.contains("novax_subtitle_offset_step=0.5\n"))
        assertTrue(text.contains("novax_decoder_priority=sw_first\n"))
        assertTrue(text.contains("novax_ui_lib_sort=SIZE\n"))
        assertTrue(text.contains("novax_update_pending_version=v1.0.0.27\n"))
    }

    @Test
    fun `未知字符串值掩码为other`() {
        val text = NvDiagReport.build(
            snapshot(
                settings = listOf(
                    // 字幕语言多选拼串不在单值档位集合内 → 掩码（用户可能手输任意串，宁掩勿透）
                    NvDiagPref("novax_subtitle_languages", NvDiagPrefValue.Str("zh,en,xx")),
                    // 版本 tag 键收到非版本字形 → 掩码
                    NvDiagPref("novax_update_skipped_tag", NvDiagPrefValue.Str("手滑输错的内容")),
                ),
            ),
        )
        assertTrue(text.contains("novax_subtitle_languages=<other>\n"))
        assertTrue(text.contains("novax_update_skipped_tag=<other>\n"))
        assertFalse(text.contains("zh,en,xx"))
        assertFalse(text.contains("手滑输错的内容"))
    }

    @Test
    fun `白名单外的键整条丢弃`() {
        val text = NvDiagReport.build(
            snapshot(
                settings = listOf(
                    // 密钥键：值绝不透出
                    NvDiagPref("novax_tmdb_api_key", NvDiagPrefValue.Str("SECRET-TMDB")),
                    // 键名带播放地址的动态键：键名与值都不透出
                    NvDiagPref("novax_softroute_http://192.168.1.50:5005/dav/a.mkv", NvDiagPrefValue.Str("dolby_vision")),
                    // 键名带源 id 的动态键：上次目录是路径
                    NvDiagPref("files_last_dir_3", NvDiagPrefValue.Str("/private/movies")),
                    // 同名档案里随便塞的键：一概不认识
                    NvDiagPref("some_unknown_key", NvDiagPrefValue.Str("whatever")),
                ),
            ),
        )
        for (marker in listOf("SECRET-TMDB", "novax_tmdb_api_key", "softroute", "192.168.1.50", "files_last_dir", "/private/movies", "some_unknown_key", "whatever")) {
            assertFalse("不应出现标记：$marker", text.contains(marker))
        }
    }

    @Test
    fun `字符串集合只输出条数`() {
        val text = NvDiagReport.build(
            snapshot(
                settings = listOf(
                    NvDiagPref("novax_ui_failed_scan_suppressed", NvDiagPrefValue.StrSet(2)),
                ),
            ),
        )
        assertTrue(text.contains("novax_ui_failed_scan_suppressed.count=2\n"))
    }

    // ---------- 段落顺序与缺省 ----------

    @Test
    fun `段落标题按固定顺序出现`() {
        val text = NvDiagReport.build(
            snapshot(settings = emptyList(), lastCrash = NvDiagLastCrash("java.lang.OutOfMemoryError", null)),
        )
        val order = listOf("[app]", "[device]", "[settings]", "[stats]", "[last_crash]")
        val idx = order.map { text.indexOf(it) }
        assertTrue("段标题都应出现：$text", idx.all { it >= 0 })
        assertEquals(idx, idx.sorted())
        assertTrue(text.indexOf("generated=") < text.indexOf("[app]"))
        // 空设置表：[settings] 段标题仍在（空段），stats 全 0 兜底
        assertTrue(text.contains("sources_jellyfin=0"))
    }

    @Test
    fun `无崩溃记录时last_crash段不出现`() {
        val text = NvDiagReport.build(snapshot(settings = emptyList(), lastCrash = null))
        assertFalse(text.contains("[last_crash]"))
        assertFalse(text.contains("exception="))
    }
}
