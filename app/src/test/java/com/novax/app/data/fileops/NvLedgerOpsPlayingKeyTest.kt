package com.novax.app.data.fileops

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.player.NvHistoryWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 在播键 history 主路径纯函数锚（收藏页与NAS文件管理 T8，T4 复审 P3-1 移交项销点）：
 * [NvLedgerOps.playingKeyOfHistoryOrUrl] 从 [NvLedgerOps.playingKeyFromActiveSpec] 抽取的
 * history 优先 / URL 回落纯函数——抽取前 spec.history 主路径（起播与通知栏切集重建的精确键）
 * 只有间接覆盖（回落路径有 Robolectric 锚），本文件 JVM 直测钉死主路径优先级。
 *
 * 纯 JVM（无 Robolectric）：用例刻意只走不触 android.net.Uri 的分支——history 主路径纯
 * Kotlin 字段读取；URL 回落锚 null 源绝对路径形态（startsWith 纯 String 判定）。NAS novax
 * 键反解（Uri.encode/decode）已在 NvLedgerOpsTest Robolectric 用例覆盖，不在此重复。
 */
class NvLedgerOpsPlayingKeyTest {

    private fun snapshot(sourceId: Long?, path: String) = NvHistoryWriter.Snapshot(
        sourceId = sourceId,
        sourceType = if (sourceId == null) SourceType.LOCAL.name else SourceType.WEBDAV.name,
        path = path,
        title = "t",
        kind = "VIDEO",
        positionMs = 0L,
        durationMs = 0L,
    )

    private fun nas(id: Long = 5L) = SourceEntity(id = id, type = SourceType.WEBDAV, nickname = "nas")

    // ---- 主路径：history 非空路径 → 精确键，videoUrl/源实体即使可反解出不同键也不参与 ----

    @Test
    fun `history主路径优先于URL反解_NAS形态`() {
        val h = snapshot(5L, "/Movies/a.mkv")
        // videoUrl 指向同源另一条目：若误走 URL 回落会得 ("/Movies/other.mkv")，主路径必须赢
        val key = NvLedgerOps.playingKeyOfHistoryOrUrl(h, "novax://5/other.mkv", nas())!!
        assertEquals(5L, key.first)
        assertEquals("/Movies/a.mkv", key.second)
    }

    /**
     * T4 复审 P1-1 家族锚（spec.history 主路径的存在意义）：LOCAL 播放的实际会话形态是
     * novaxSource=null + history.sourceId=null + 绝对路径——主路径必须给出 (null, abs)
     * 本地账本键，LOCAL 在播禁写才成立。
     */
    @Test
    fun `history主路径_LOCAL形态_null源绝对路径`() {
        val abs = "/storage/emulated/0/Movies/a.mkv"
        val h = snapshot(null, abs)
        val key = NvLedgerOps.playingKeyOfHistoryOrUrl(h, abs, null)!!
        assertNull("LOCAL 账本键 sid=null", key.first)
        assertEquals(abs, key.second)
    }

    // ---- 回落：history 空路径 → playingKeyOfSpecUrl（此处只锚无 Uri 的 null 源分支） ----

    @Test
    fun `history空路径回落URL反解_null源绝对路径`() {
        val abs = "/storage/emulated/0/Movies/b.mkv"
        val h = snapshot(null, " ")
        val key = NvLedgerOps.playingKeyOfHistoryOrUrl(h, abs, null)!!
        assertNull(key.first)
        assertEquals(abs, key.second)
    }

    @Test
    fun `history空路径且URL不可反解_得null_不拦截`() {
        val h = snapshot(null, "")
        assertNull(NvLedgerOps.playingKeyOfHistoryOrUrl(h, "https://example.com/v.mp4", null))
    }
}
