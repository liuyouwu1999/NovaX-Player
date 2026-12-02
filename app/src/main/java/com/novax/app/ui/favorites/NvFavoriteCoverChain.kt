package com.novax.app.ui.favorites

import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType

/**
 * 收藏封面查找链（收藏页与NAS文件管理 T7，设计 §5.4；首页/收藏页同口径纯函数层）：
 *
 * 1. **媒体库 JOIN**：observeAllWithThumb 已带 thumbnailPath（密文行 JOIN 落空的补查在
 *    调用方 VM 完成，本层吃补查后的值）——命中直用；
 * 2. **sizeBytes != null → 文件页旁路磁盘缓存**（ThumbCache.browserThumbFile；键构造一律
 *    经注入的 [NvFavoriteCoverInput] lookup，禁止自拼公式）——**零网络**；LOCAL 收藏键 =
 *    (null, 绝对路径)，按 HomeViewModel.enrichLocalThumbs 先例做绝对路径→源 id 反查，
 *    反查命中先查媒体库（media_items 抽帧真帧优先，同先例）落空再查旁路缓存；
 * 3. **sizeBytes == null（老收藏）且 NAS 文件行 → 仅收藏页 stat 兜底**（[statBackfillTargets]
 *    给出目标行清单；stat/回填接线在 FavoritesViewModel，**首页永不消费本层第 3 级**——
 *    首页 favoritesWithScan 只消费 1/2 级，恒零网络）。
 *
 * 文件夹收藏无 size 概念（写点恒 null），防御性在 2/3 级一并排除（恒走媒体库/占位）。
 */

/** 封面链输入（收藏行扁平形态；[joinThumb] = 1 级 JOIN 值，含 VM 密文补查后的结果） */
internal data class NvFavoriteCoverInput(
    val sourceId: Long?,
    val path: String,
    val kind: String,
    val sizeBytes: Long?,
    val joinThumb: String?,
)

/** LOCAL 源 (源id, 去尾分隔符根路径) 列表（HomeViewModel.enrichLocalThumbs 同口径；空根滤除） */
internal fun localRootsOf(sources: List<SourceEntity>): List<Pair<Long, String>> =
    sources.asSequence()
        .filter { it.type == SourceType.LOCAL }
        .map { it.id to it.shareOrPath.trimEnd('/', '\\') }
        .filter { it.second.isNotEmpty() }
        .toList()

/**
 * 封面链 1→2 级解析（纯函数，suspend 因 mediaItemsLookup/bypassLookup 可挂起）：
 * 返回该行应展示的封面文件路径；null = 占位（渐变/首字母兜底由卡片组件承担）。
 * 每行至多一次 mediaItemsLookup（LOCAL 反查命中时）+ 一次 bypassLookup，零网络。
 *
 * @param locals LOCAL 源 (源id, 归一根路径) 列表（[localRootsOf] 产物）
 * @param mediaItemsLookup (源id, 源内相对路径) → media_items.thumbnailPath（LOCAL 反查命中后优先查库）
 * @param bypassLookup (源id, 源内相对路径, sizeBytes) → 旁路缓存封面绝对路径（实现内一律经
 *   ThumbCache.browserThumbFile 构造键；文件存在且非空才返回）
 */
internal suspend fun resolveFavoriteCover(
    input: NvFavoriteCoverInput,
    locals: List<Pair<Long, String>>,
    mediaItemsLookup: suspend (sourceId: Long, relPath: String) -> String?,
    bypassLookup: suspend (sourceId: Long, relPath: String, sizeBytes: Long) -> String?,
): String? {
    // 1 级：媒体库 JOIN（含 VM 密文补查）命中直用
    if (input.joinThumb != null) return input.joinThumb
    // 文件夹恒走媒体库/占位（无 size 概念，写点恒 null；防御非 null 也不查旁路）
    if (input.kind == FavoriteEntity.KIND_FOLDER) return null
    // 2 级：需要 sizeBytes 快照才可构造旁路键；null（老收藏）恒 null（3 级 stat 兜底回填后重放生效）
    val size = input.sizeBytes ?: return null
    return when {
        // NAS 行：fav.path 即源内相对路径，直查旁路
        input.sourceId != null -> bypassLookup(input.sourceId, input.path, size)
        // LOCAL 行：绝对路径 → 源 id 反查（enrichLocalThumbs 先例：严格位于根下一段起）
        else -> {
            val abs = input.path
            val hit = locals.firstNotNullOfOrNull { (sid, root) ->
                if (abs.length > root.length + 1 && abs.startsWith("$root/")) {
                    sid to abs.substring(root.length)
                } else {
                    null
                }
            } ?: return null
            // 反查命中：媒体库真帧优先（先例口径），落空再查旁路缓存
            mediaItemsLookup(hit.first, hit.second)?.let { return it }
            bypassLookup(hit.first, hit.second, size)
        }
    }
}

/**
 * 3 级 stat 兜底目标清单（纯函数）：sizeBytes == null 的 **NAS 文件行**（sourceId 非空、
 * 非 FOLDER）。LOCAL 老收藏不进 stat（设计 §5.4 只点名 NAS；LOCAL 行由文件页列目录
 * 懒自愈回填，T4 已接线）。返回保持原列表顺序（批量 stat 顺序稳定）。
 */
internal fun statBackfillTargets(inputs: List<NvFavoriteCoverInput>): List<NvFavoriteCoverInput> =
    inputs.filter {
        it.sourceId != null && it.kind != FavoriteEntity.KIND_FOLDER && it.sizeBytes == null
    }
