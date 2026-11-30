package com.novax.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 收藏（C11 §3.1，MediaDb v2 新增表）。
 *
 * 唯一键 (sourceId, path) 与 watch_history 同一套 NULL 唯一索引注意事项：
 * 增删一律经「先查后写/删」的 toggle 流程（HomeViewModel/FilesViewModel/DetailScreen）。
 * - sourceId：NAS 源 id；本地文件/假数据影片为 null
 * - path：源内路径 / 本地绝对路径；假数据影片 = mediaId（如 "m1"）
 */
@Entity(
    tableName = "favorites",
    indices = [Index(value = ["sourceId", "path"], unique = true)],
)
data class FavoriteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sourceId: Long?,
    val path: String,
    val title: String,
    val kind: String,       // WatchKind.name（与历史共用枚举）
    val addedAt: Long,      // epoch millis，收藏行排序键
    // 隐私功能 Task 2 尾插（MediaDb v7，ALTER TABLE ADD COLUMN 可空无 DEFAULT 一致）：
    // 非 null ⇒ 密文行（path=HMAC hex、title=标题密文、本列=路径密文）；null ⇒ 旧明文行
    val pathCipher: String? = null,
    // 收藏页与NAS文件管理 T6 尾插（MediaDb v8，同 v7 pathCipher 姿势：可空无 DEFAULT）：
    // 收藏时文件大小快照（字节），收藏封面旁路缓存键（ThumbCache.browserThumbFile）用；
    // 文件夹收藏恒 null（无 size 概念）；v7 及更早旧行为 null → 收藏页 stat 兜底回填
    // （updateSizeBytes）。明文数值不含隐私，密文行（pathCipher != null）同样照记。
    val sizeBytes: Long? = null,
) {
    companion object {
        /**
         * kind 列的文件夹收藏值（收藏页与NAS文件管理 T6）：kind 列存 WatchKind.name 字符串，
         * WatchKind 枚举本身不含 FOLDER（valueOf 全仓零消费点已核实）——本值只作字符串
         * 落库/比对（收藏页与首页按 kind 出卡），不参与 WatchKind 强类型消费。
         */
        const val KIND_FOLDER = "FOLDER"
    }
}
