package com.novax.app.data.diag

import com.novax.app.data.db.SourceType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断文本组装（2026-12-24「导出诊断日志」）：[NvDiagSnapshot]（普通数据类）→ 纯文本。
 * 纯函数、零 Android 依赖，JVM 单测直接覆盖。
 *
 * 隐私红线在文本层的落法（采集端已只放安全值进快照，这里是第二道防线）：
 * - [settings] 只渲染 [WHITELIST] 里登记过的键，且按登记顺序输出；键名带源 id/URL 的动态键
 *   （files_last_dir_<sourceId>、novax_softroute_<url>）与密钥类键（novax_tmdb_api_key）
 *   天然不在表内，就算混进快照也会被整条丢弃；
 * - 字符串值只有命中该键的已知档位集合（或版本号字形）才原样输出，否则一律 `<other>`；
 * - 集合值只输出条数；崩溃段只要类名 + 时间（解析见 [NvDiagCrashParse]）。
 *
 * 段标题用固定英文标记（[app]/[device]/[settings]/[stats]/[last_crash]），方便机器解析；
 * 值保持人能读懂。
 */
object NvDiagReport {

    /** 未知字符串值占位（不透出原值）；类名解不出的占位见 NvDiagCrashParse.UNPARSED */
    const val MASKED = "<other>"

    private const val UNKNOWN = "unknown"

    // ---------------- 设置键白名单（唯一出口；新增设置键要导出时来这里登记） ----------------

    private enum class Kind { BOOL, NUM, DEC, STR, STR_SET }

    private class Slot(
        val key: String,
        val kind: Kind,
        /** STR 键的已知档位集合；null 时走 [versionShape] 或一律掩码 */
        val allowed: Set<String>? = null,
        /** STR 键的备选放行口径（如版本号 v1.0.0.27 字形）；不命中 [allowed] 时再试本式 */
        val versionShape: Boolean = false,
    )

    /**
     * 白名单（即导出顺序）。来路逐条核对过（2026-12-24）：
     * - player/PlayerPrefs.kt 全部 UI 设置键 + 播放器记忆值（倍速/延迟毫秒，数值无隐私）；
     * - MainActivity novax_ui_prefs 的 UI 偏好键 + data/update/UpdatePrefs.kt 更新器键；
     * - **未登记**：novax_tmdb_api_key（密钥）、novax_softroute_*（键名含播放地址）、
     *   novax_soft_unsupported_audio_mimes（已删历史键）、novax_softroute_migrated_ffaudio
     *   （迁移标记非设置）、novax_seek_swipe_sensitivity（退役键）、novax_privacy_agreed_*
     *   （政策同意记录非设置）；novax_settings（电池标记/文件排序，FilesViewModel 私有委托
     *   无法安全复用，整文件跳过）与隐私锁 nvp_*（含 PIN 密文）两个文件同样整文件不导出。
     */
    private val WHITELIST: List<Slot> = listOf(
        // 播放器
        Slot("novax_left_slowmo", Kind.BOOL),
        Slot("novax_long_press_speed_enabled", Kind.BOOL),
        Slot("novax_long_press_speed", Kind.DEC),
        Slot("novax_mute_above_2x", Kind.BOOL),
        Slot("novax_double_tap_seek_seconds", Kind.NUM),
        Slot("novax_swipe_full_percent", Kind.NUM),
        Slot("novax_precise_seek", Kind.BOOL),
        Slot("novax_resume_on_open", Kind.BOOL),
        Slot("novax_background_play", Kind.BOOL),
        Slot("novax_half_lock_enabled", Kind.BOOL),
        Slot("novax_control_style", Kind.STR, allowed = setOf("classic", "minimal", "streaming")),
        Slot("novax_playback_speed_mode", Kind.STR, allowed = setOf("fixed", "remember")),
        Slot("novax_playback_last_speed", Kind.DEC),
        Slot("novax_playback_quality", Kind.STR, allowed = setOf("ORIGINAL", "P20M", "P10M", "P4M", "P2M", "AUTO")),
        Slot("novax_aspect_mode", Kind.STR, allowed = setOf("FIT", "FILL", "R16_9", "R4_3")),
        Slot("novax_metered_remind_mode", Kind.STR, allowed = setOf("every", "session_once", "never")),
        Slot("novax_metered_play_remind", Kind.BOOL),
        Slot("novax_decoder_priority", Kind.STR, allowed = setOf("auto", "hw_first", "sw_first")),
        Slot("novax_auto_next", Kind.BOOL),
        Slot("novax_auto_orient_on_switch", Kind.BOOL),
        Slot("novax_pip_auto", Kind.BOOL),
        Slot("novax_rmvb_frame_skip", Kind.BOOL),
        Slot("novax_audio_passthrough", Kind.BOOL),
        Slot("novax_audio_preserve_pitch", Kind.BOOL),
        Slot("novax_audio_language", Kind.STR, allowed = setOf("auto", "zh", "en", "ja")),
        Slot("novax_av_offset_ms", Kind.NUM),
        Slot("novax_buffer_level", Kind.STR, allowed = setOf("low", "medium", "high")),
        Slot("novax_net_connect_timeout_seconds", Kind.NUM),
        Slot("novax_smb_read_block", Kind.STR, allowed = setOf("256KB", "512KB", "1MB", "4MB")),
        Slot("novax_smb_prefetch", Kind.BOOL),
        Slot("novax_lan_discovery", Kind.BOOL),
        Slot("novax_thumb_metered", Kind.BOOL),
        // 媒体库（ui/settings/MediaLibrarySettings.kt 两键，同落 novax_player_prefs 文件）
        Slot("novax_scan_autoscan", Kind.BOOL),
        Slot("novax_lib_scrape_global", Kind.BOOL),
        // 字幕
        Slot("novax_subtitle_auto_load", Kind.BOOL),
        Slot("novax_subtitle_languages", Kind.STR, allowed = setOf("auto", "zh", "en", "ja", "ko")),
        Slot("novax_subtitle_encoding", Kind.STR, allowed = setOf("auto", "utf-8", "gbk", "big5")),
        Slot("novax_subtitle_size", Kind.STR, allowed = setOf("0.85", "1.0", "1.25")),
        Slot("novax_subtitle_offset_step", Kind.DEC),
        Slot("novax_subtitle_delay_ms", Kind.NUM),
        Slot("novax_volume_boost", Kind.STR, allowed = setOf("1.0", "1.5", "2.0")),
        // 界面
        Slot("novax_ui_theme", Kind.STR, allowed = setOf("dark", "light", "system")),
        Slot("novax_ui_poster_columns", Kind.STR, allowed = setOf("auto", "2", "3", "4")),
        Slot("novax_ui_show_file_size", Kind.BOOL),
        Slot("novax_ui_start_tab", Kind.STR, allowed = setOf("home", "library", "files")),
        Slot("novax_ui_back_exit", Kind.BOOL),
        Slot("novax_app_language", Kind.STR, allowed = setOf("auto", "zh", "zh-TW", "en", "ko", "ja")),
        Slot("novax_ui_lib_sort", Kind.STR, allowed = setOf("ADDED", "TITLE", "SIZE")),
        Slot("novax_ui_failed_scan_suppressed", Kind.STR_SET),
        Slot("novax_notif_perm_asked", Kind.BOOL),
        Slot("novax_has_real_history", Kind.BOOL),
        // 更新器（data/update/UpdatePrefs.kt；版本 tag 用字形放行，其余原样）
        Slot("novax_update_auto_check", Kind.BOOL),
        Slot("novax_update_last_check_millis", Kind.NUM),
        Slot("novax_update_download_id", Kind.NUM),
        Slot("novax_update_download_source", Kind.NUM),
        Slot("novax_update_pending_version", Kind.STR, versionShape = true),
        Slot("novax_update_skipped_tag", Kind.STR, versionShape = true),
    )

    /** 白名单键名集合（采集端调试用；渲染只按 [WHITELIST] 顺序遍历） */
    val whitelistedKeys: Set<String> = WHITELIST.map { it.key }.toSet()

    /** 版本 tag 字形（v1.0.0.27）：字符集收死，防止用户数据形态的字符串钻进来 */
    private val versionTag = Regex("^v[0-9.]+\$")

    fun build(snapshot: NvDiagSnapshot): String {
        // 生成时间行格式（固定 Locale.US，机器可解析）；SimpleDateFormat 非线程安全，按调用新建
        val lineFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val byKey = snapshot.settings.associateBy { it.key }
        val sb = StringBuilder()
        sb.appendLine("NovaX diagnostics")
        sb.appendLine("generated=" + lineFormat.format(Date(snapshot.generatedAtMs)))
        sb.appendLine()
        sb.appendLine("[app]")
        sb.appendLine("versionName=" + snapshot.versionName.ifBlank { UNKNOWN })
        sb.appendLine("versionCode=" + snapshot.versionCode)
        sb.appendLine("applicationId=" + snapshot.applicationId)
        sb.appendLine("debugBuild=" + snapshot.debugBuild)
        sb.appendLine()
        sb.appendLine("[device]")
        sb.appendLine("model=" + snapshot.deviceModel.ifBlank { UNKNOWN })
        sb.appendLine("androidVersion=" + snapshot.androidRelease.ifBlank { UNKNOWN })
        sb.appendLine("sdkInt=" + snapshot.sdkInt)
        sb.appendLine()
        sb.appendLine("[settings]")
        for (slot in WHITELIST) {
            val pref = byKey[slot.key] ?: continue
            renderPref(slot, pref)?.let { sb.appendLine(it) }
        }
        sb.appendLine()
        sb.appendLine("[stats]")
        for (type in SourceType.entries) {
            val label = "sources_" + type.name.lowercase(Locale.US)
            sb.appendLine(label + "=" + (snapshot.sourceCounts[type] ?: 0))
        }
        sb.appendLine("media_items=" + snapshot.mediaItemCount)
        sb.appendLine("watch_history=" + snapshot.historyCount)
        sb.appendLine("favorites=" + snapshot.favoriteCount)
        sb.appendLine("thumb_cache_files=" + snapshot.thumbCacheFiles)
        sb.appendLine("cache_bytes=" + snapshot.cacheBytes)
        snapshot.lastCrash?.let { crash ->
            sb.appendLine()
            sb.appendLine("[last_crash]")
            sb.appendLine("time=" + (crash.time ?: UNKNOWN))
            sb.appendLine("exception=" + crash.exceptionClass.ifBlank { NvDiagCrashParse.UNPARSED })
        }
        return sb.toString()
    }

    /**
     * 白名单单项渲染：类型与登记不符（理论不可达，DataStore 类型分诊保证）或字符串不在
     * 已知档位 → 返回 null / 掩码，绝不透出原值。
     */
    private fun renderPref(slot: Slot, pref: NvDiagPref): String? {
        return when (slot.kind) {
            Kind.BOOL -> (pref.value as? NvDiagPrefValue.Bool)?.let { slot.key + "=" + it.v }
            Kind.NUM -> (pref.value as? NvDiagPrefValue.Num)?.let { slot.key + "=" + it.v }
            Kind.DEC -> (pref.value as? NvDiagPrefValue.Dec)?.let { slot.key + "=" + it.v }
            Kind.STR_SET -> (pref.value as? NvDiagPrefValue.StrSet)?.let { slot.key + ".count=" + it.count }
            Kind.STR -> (pref.value as? NvDiagPrefValue.Str)?.let {
                val ok = (slot.allowed != null && it.v in slot.allowed) ||
                    (slot.versionShape && versionTag.matches(it.v))
                slot.key + "=" + if (ok) it.v else MASKED
            }
        }
    }
}
