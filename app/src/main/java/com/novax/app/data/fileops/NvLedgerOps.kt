package com.novax.app.data.fileops

import android.net.Uri
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import com.novax.app.data.NvPaths
import com.novax.app.data.db.FavoriteDao
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.MediaItemDao
import com.novax.app.data.db.PrivacyRuleDao
import com.novax.app.data.db.SourceDao
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.db.WatchHistoryDao
import com.novax.app.data.db.WatchHistoryEntity
import com.novax.app.data.privacy.NvFavoriteCipherRows
import com.novax.app.data.privacy.NvFavoriteDirect
import com.novax.app.data.privacy.NvHistoryCipherRows
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyIndex
import com.novax.app.data.privacy.NvSecureWipe
import com.novax.app.data.scanner.ScanRoots
import com.novax.app.player.NvHistoryDirect
import com.novax.app.player.NvHistoryWriter
import com.novax.app.player.PlaybackService
import com.novax.app.player.SOFT_ROUTE_KEY_PREFIX
import java.io.File

/**
 * 在播键数据源（进程内查询通道，收藏页与NAS文件管理 T3 交付形态）：写操作的在播保护
 * （设计 §5.2）需要知道「当前正在播放的条目」——查询形态为账本键 (sourceId, path)：
 * - NAS = (sourceId, 源内 normalize 路径)；LOCAL = (null, 绝对路径原串)，与
 *   FilesViewModel.mediaKeyOf 同一口径；
 * - T4 接线：从 PlaybackService.activeSpec().url 反解出账本键注入（novax:// 前缀剥除 +
 *   Uri.decode；LOCAL 原串）；本任务不打通播放服务（设计允许）。
 */
fun interface NvPlayingKeySource {
    /** 当前在播条目的账本键；无在播（服务未运行/已停止）→ null */
    fun currentPlayingKey(): Pair<Long?, String>?
}

/**
 * 账本迁移/清理统一层（收藏页与NAS文件管理 T3，设计 §5.2「统一迁移语义，LOCAL + NAS 同待遇」）：
 * rename/move 走 [migrateKeysForRename]（四表键迁移 + sources 两 JSON 列回写）+
 * [migratePathKeysForRename]（软解路由键 / files_last_dir 两 DataStore 持有点）；
 * delete 走 [purgeKeysForDelete]（NvSecureWipe 真抹除管道）+ [purgePathKeysForDelete]。
 *
 * 三套键逐表映射（不得混用，设计 §5.2；既有 cascadePurgeLocalKeys 的 abs 直喂 media_items
 * 是隐性漏匹配，本层修正而非照抄）：
 * - favorites / watch_history：键 = (sourceId, path)，LOCAL 行 = (null, 绝对路径)
 *   （mediaKeyOf 口径）；密文行在 HMAC(path) hash 键上（pathCipher=路径密文）。
 * - media_items：键 = (sourceId 非空, 源内相对路径)；LOCAL 的绝对路径必须做 abs→rel 转换
 *   （复用 resolveViewPath / enrichLocalThumbs 的根前缀反查口径，本层按源根直接推导）。
 * - privacy_rules：(sourceId, dirCipher 相对路径 + keyHash)，沿用既有前缀迁移/清理函数
 *   （本层收口实现，FilesViewModel 原私有实现委托至此，逻辑逐行保持）。
 *
 * UNIQUE(sourceId, path) 碰撞策略（三表同款）：迁移目标键已存在行 → 先 DAO 删目标行再改写
 * 落行（账本收敛单行、事务不炸；账本不是文件系统，不适用「同名不覆盖」红线）——设计 §5.2
 * 拍板，Robolectric 用例钉死。
 *
 * 密文行迁移口径（简报定稿）：迁移 = HMAC(newPath) 改写 + pathCipher 重加密 + title 密文
 * 原样保留；归属已确证（hash 键精确命中）而解不开 → 删除（fail-closed，BROKEN 密文行所有
 * 读链本就滤除，删除不留旧键幽灵、不外露）；目录枚举中解不开的嵌套子级行**无法判定归属**
 * （HMAC 无前缀性、解密失败即失配）→ 不动（保守：不越权删无关锁定行，W 级留痕）。
 *
 * 明确不动清单（设计 §5.2 勘察定稿）：media_items 的 scrapePosterPath 列（本地 cache 绝对
 * 路径与行内 path 解耦）、thumbnailPath 引用（绝对路径不破）、sizeBytes/mtime 锚（迁移只改
 * path 键列，name/nameLower 由下次扫描按新路径重算时刷新——设计已接受重抽帧一次的同类成本）；
 * NvHistoryDirect 会话内进度记忆（进程内存）只在精确键删除时顺带清除（目录枚举无记忆枚举
 * 通道，进程死即失，无跨会话残留）。
 *
 * 简报签名草图差量说明：migrateKeysForRename/purgeKeysForDelete 收 (db, cipher, source, …)
 * 而非 (db, privacy, cipher, sourceId: Long?, …)——media_items/privacy_rules 需要非空
 * sources.id 且 LOCAL 需 shareOrPath 推导绝对路径键，裸 sourceId 无法承载；密文工具链经
 * cipher 注入（NvFavoriteDirect 内核同款），规则迁移后的快照刷新走 DAO 失效广播
 * （NvPrivacyAccess 既有 observeAll 常驻监），NvPrivacyAccess 无参与面故不收。
 *
 * DataStore 与 Room 无跨存储事务：DataStore 两个持有点独立函数、每步 runCatching 尽力而为
 * （软解路由记忆/上次目录丢失均可自愈或无感，绝不影响 Room 账本事务的成败）。
 */
object NvLedgerOps {

    private const val TAG = "NvLedgerOps"

    /** files_last_dir_<sourceId> DataStore 键名（novax_ui_prefs）：唯一构造点，NvBrowserPolicy.lastDirPrefsKey 委托至此 */
    internal const val FILES_LAST_DIR_KEY_PREFIX = "files_last_dir_"

    fun filesLastDirKey(sourceId: Long): String = "$FILES_LAST_DIR_KEY_PREFIX$sourceId"

    /** 默认在播键源：恒无在播（T4 接线前写保护退化为不拦截——保守缺省，接口形态先行交付） */
    val playingKeyNone: NvPlayingKeySource = NvPlayingKeySource { null }

    // ---------- 在播键判定（设计 §5.2 在播保护） ----------

    /**
     * 写操作目标是否为当前在播条目：账本键精确相等（双侧 NvPaths 归一，消除分隔符漂移）。
     * [currentPlayingKey] 为 null（无在播）→ 恒 false；目录命中在播子级的扩展判定不在此做——
     * 精确条目判定为本函数，调用方（T4）可按需叠加 NvPaths.isChildOf。
     */
    fun isCurrentlyPlaying(currentPlayingKey: Pair<Long?, String>?, sourceId: Long?, path: String): Boolean {
        val cur = currentPlayingKey ?: return false
        if (cur.first != sourceId) return false
        return NvPaths.normalize(cur.second) == NvPaths.normalize(path)
    }

    /**
     * 写操作目标是否命中在播保护（收藏页与NAS文件管理 T4 接线，T3-P2-6 移交项销点）：
     * - 精确条目：[isCurrentlyPlaying]（文件写目标必经）；
     * - 目录目标（rename/delete/move 的对象是目录）：叠加子级判定——在播条目落在该目录
     *   前缀之下同样拒绝（否则目录改名/删除后 NvHistoryWriter 按旧 path 键续写，迁移/清理
     *   后新旧两行并存的幽灵行，设计 §5.2「在播保护」的目录形态）。
     * 精确相等含目录自身在播（正在播放的目录条目不可右键操作同口径）。
     */
    fun isWriteTargetPlaying(
        currentPlayingKey: Pair<Long?, String>?,
        sourceId: Long?,
        path: String,
        isDir: Boolean,
    ): Boolean {
        if (isCurrentlyPlaying(currentPlayingKey, sourceId, path)) return true
        if (!isDir) return false
        val cur = currentPlayingKey ?: return false
        if (cur.first != sourceId) return false
        return NvPaths.isChildOf(NvPaths.normalize(path), NvPaths.normalize(cur.second))
    }

    // ---------- 在播键反解（PlaybackService → 账本键，T4 注入 NvPlayingKeySource 用） ----------

    /**
     * 默认在播键源取值：从 PlaybackService.activeSpec() 取当前在播条目的**账本键**
     * （服务未运行 / 无会话规格 → null = 不拦截，保守缺省）。
     *
     * 首选 `spec.history`（[com.novax.app.player.NvHistoryWriter.Snapshot]）：它按
     * mediaKeyOf 口径自带来精确键——LOCAL=(null, 绝对路径)、NAS=(sid, 源内相对路径)，
     * 起播与通知栏切集都会重建。**不可只靠 videoUrl 反解**（T4 复审 P1-1）：LOCAL 播放走
     * 非 novax 分支，`novaxSource=null` 而 videoUrl 为裸绝对路径——旧反解遇 null 源直接
     * 返回 null，导致 LOCAL 在播禁写整体失效。history 缺失/空路径时才回落 URL 反解
     * （NAS 形态仍可由 novax:// 键还原）。
     */
    fun playingKeyFromActiveSpec(): Pair<Long?, String>? {
        val spec = PlaybackService.activeSpec() ?: return null
        return playingKeyOfHistoryOrUrl(spec.history, spec.videoUrl, spec.novaxSource)
    }

    /**
     * 会话规格字段 → 账本键（history 主路径优先、URL 回落；纯函数可测，收藏页与NAS文件管理
     * T8 抽取自 [playingKeyFromActiveSpec]，T4 复审 P3-1 移交项：spec.history 主路径此前无
     * 直接单测锚，抽纯函数后本函数可 JVM 直测）。行为与抽取前逐行等价：
     * - history.path 非空 → (history.sourceId, history.path) 精确键（mediaKeyOf 口径，起播
     *   与通知栏切集都会重建）；
     * - history 缺失/空路径 → 回落 [playingKeyOfSpecUrl]（NAS novax:// 键反解）。
     */
    internal fun playingKeyOfHistoryOrUrl(
        history: NvHistoryWriter.Snapshot,
        videoUrl: String,
        source: SourceEntity?,
    ): Pair<Long?, String>? {
        if (history.path.isNotBlank()) return history.sourceId to history.path
        return playingKeyOfSpecUrl(videoUrl, source)
    }

    /**
     * 会话规格 → 账本键反解（playUrl 构造的逆形，纯函数可测；history 回落路径）：
     * - source 为 null（LOCAL 播放的实际形态）且 videoUrl 为绝对路径 → (null, url) 本地账本键；
     * - LOCAL 源：videoUrl 即绝对路径原串（NvPlaybackLauncher.localPath 口径）→ (null, url)；
     * - 其余源（novax 逻辑键）：`novax://<id>` + Uri.encode(normalize(path), "/") → 剥前缀 +
     *   Uri.decode 还原 (sourceId, 源内路径)；前缀不符 / id 段边界不咬（"novax://5" 不吃
     *   "novax://55/x"，与 softRouteBodyHits 同款防御）/ 非路径开头 → null（反解不猜）。
     * JELLYFIN 会话的 novax 键同样可反解（其账本键形态一致；写操作本就不入口，反解仅用于
     * 与其他源目标比较，sid 不同恒不命中）。
     */
    internal fun playingKeyOfSpecUrl(videoUrl: String, source: SourceEntity?): Pair<Long?, String>? {
        if (source == null) {
            // LOCAL 播放形态：novaxSource=null + 裸绝对路径（T4 复审 P1-1 的直证形态）
            return if (videoUrl.startsWith("/")) null to videoUrl else null
        }
        if (source.type == SourceType.LOCAL) return null to videoUrl
        val prefix = "novax://" + source.id
        if (!videoUrl.startsWith(prefix)) return null
        val encoded = videoUrl.substring(prefix.length)
        if (!encoded.startsWith("/")) return null
        return source.id to Uri.decode(encoded)
    }

    // ---------- Room 账本（四表 + sources 两 JSON 列） ----------

    /**
     * 改名/移动的账本键迁移（Room withTransaction 单事务）：favorites / watch_history /
     * media_items 三表键改写（UNIQUE 碰撞先删目标行）+ 目录改名的 privacy_rules 前缀迁移 +
     * sources.scanRoots / excludedDirs JSON 前缀改写（T1 rewritePathsInJson，null=全删回退
     * 扫根的既有契约）。[source] 供键推导（type/shareOrPath/id）；JSON 两列回写前经
     * SourceDao.getById 重读库内最新行（T3-P2-2：防 stale 整行回写）。
     * JELLYFIN 无文件系统语义 → no-op 防御。
     */
    suspend fun migrateKeysForRename(
        db: MediaDb,
        cipher: NvPrivacyCipher,
        source: SourceEntity,
        fromPath: String,
        toPath: String,
        isDir: Boolean,
    ) {
        if (source.type == SourceType.JELLYFIN) {
            Log.w(TAG, "ledger migrate skipped: jellyfin has no fs entry source=" + source.id)
            return
        }
        val k = renameKeysOf(source, fromPath, toPath)
        if (k.relFrom == k.relTo) return   // no-op 防御（同名拒绝在调用侧）
        db.withTransaction {
            migrateFavorites(db.favoriteDao(), cipher, k, isDir)
            migrateHistory(db.watchHistoryDao(), cipher, k, isDir)
            migrateMediaItems(db.mediaItemDao(), source.id, k, isDir)
            if (isDir) {
                migratePrivacyRulesForRename(
                    cipher,
                    db.privacyRuleDao(),
                    source.id,
                    k.relFrom,
                    k.relTo,
                    NvPaths.fileNameOf(k.relTo),
                )
            }
            rewriteSourcePathColumns(db.sourceDao(), source, k, isDelete = false)
        }
    }

    /**
     * 删除的账本清理（NvSecureWipe 真抹除管道包住：secure_delete=ON → 删行 → checkpoint）。
     * **block 内删除一律 DAO，禁 raw execSQL**（设计 §5.2 红线：execSQL 不触发 Room
     * InvalidationTracker，favoriteDao.observeAllWithThumb 等消费方会 stale 到重启——v1.0.0.9
     * 已知地雷；DAO DELETE 同样广播失效且抹除语义不受损）。清 favorites / watch_history /
     * media_items（含 thumbnailPath 文件删）/ privacy_rules（目录时）+ sources 两 JSON 列
     * 命中项移除（全删 → 列写 null）。scrapePosterPath 列与行内 sizeBytes/mtime 锚随整行删除
     * 一并不存（迁移场景不适用本函数）。JELLYFIN no-op 防御同 [migrateKeysForRename]。
     */
    suspend fun purgeKeysForDelete(
        db: MediaDb,
        cipher: NvPrivacyCipher,
        source: SourceEntity,
        path: String,
        isDir: Boolean,
    ) {
        if (source.type == SourceType.JELLYFIN) {
            Log.w(TAG, "ledger purge skipped: jellyfin has no fs entry source=" + source.id)
            return
        }
        NvSecureWipe.wiping(db) { purgeInsideWipe(db, cipher, source, path, isDir) }
    }

    /**
     * wipe block 内核（DAO-only，无管道包装）：供已处于 [NvSecureWipe.wiping] 或 Room 事务
     * 中的调用方复用（FilesViewModel 既有 delete 流自带外层 wiping / rename 流自带
     * withTransaction——嵌套 wiping 会在事务内反复 PRAGMA 跳线程，刻意拆开）。
     * 独立调用删除场景一律走 [purgeKeysForDelete]（管道完整）。
     * JELLYFIN no-op 防御（T3-P2-1 移交项销点）：本内核会被既有调用方的外层管道直接复用，
     * 不经 [purgeKeysForDelete] 的前置守卫——此处重复同款守卫保证任何复用路径下 Jellyfin
     * 会话（无文件系统条目语义）都不产生账本写。
     */
    internal suspend fun purgeInsideWipe(
        db: MediaDb,
        cipher: NvPrivacyCipher,
        source: SourceEntity,
        path: String,
        isDir: Boolean,
    ) {
        if (source.type == SourceType.JELLYFIN) {
            Log.w(TAG, "ledger purge skipped inside wipe: jellyfin has no fs entry source=" + source.id)
            return
        }
        val k = renameKeysOf(source, path, path)
        purgeFavorites(db.favoriteDao(), cipher, k, isDir)
        purgeHistory(db.watchHistoryDao(), cipher, k, isDir)
        purgeMediaItems(db.mediaItemDao(), source.id, k, isDir)
        if (isDir) deletePrivacyRulesUnderDir(cipher, db.privacyRuleDao(), source.id, k.relFrom)
        rewriteSourcePathColumns(db.sourceDao(), source, k, isDelete = true)
    }

    // ---------- DataStore 路径持有点（软解路由键 + files_last_dir） ----------

    /**
     * rename/move 的 DataStore 路径持有点迁移（设计 §5.2-4-3/4）：
     * - novax_softroute_<播放地址>（novax_player_prefs，全工程唯一无界增长残留）：文件 = 键对
     *   严格重建（NvFileOpsPolicy.planSoftRouteKeyRename，读旧值写新键删旧键）；目录 = 键名
     *   枚举前缀改写（嵌套子级键无前缀可寻址性）。NAS 键体 = novax://<id> + Uri.encode(
     *   normalize(rel), "/")，LOCAL 键体 = 绝对路径原串（与 playUrl 落盘形态一致）。
     * - files_last_dir_<sourceId>（novax_ui_prefs）：仅目录改名/移动前缀改写（文件不动；
     *   保「回到原目录」体验，不迁移也能自愈回落根目录）；delete 不动（见 purge 版）。
     */
    suspend fun migratePathKeysForRename(
        source: SourceEntity,
        fromPath: String,
        toPath: String,
        isDir: Boolean,
        playerPrefs: DataStore<Preferences>,
        uiPrefs: DataStore<Preferences>,
    ) {
        if (source.type == SourceType.JELLYFIN) return
        val isLocal = source.type == SourceType.LOCAL
        val k = renameKeysOf(source, fromPath, toPath)
        if (k.relFrom == k.relTo) return
        runCatching {
            playerPrefs.edit { m ->
                if (!isDir) {
                    val (oldKey, newKey) = NvFileOpsPolicy.planSoftRouteKeyRename(
                        softRouteUrlOf(source.id, isLocal, k.ledgerFrom, k.relFrom),
                        softRouteUrlOf(source.id, isLocal, k.ledgerTo, k.relTo),
                    ) ?: return@edit
                    val value = m[stringPreferencesKey(oldKey)] ?: return@edit   // 无旧记忆无需迁移
                    m[stringPreferencesKey(newKey)] = value                      // 读旧值写新键
                    m.remove(stringPreferencesKey(oldKey))                       // 删旧键（PlayerPrefs edit{} sweep 先例）
                } else {
                    val names = m.asMap().keys.map { it.name }
                        .filter { it.startsWith(SOFT_ROUTE_KEY_PREFIX) }
                    for (name in names) {
                        val body = name.removePrefix(SOFT_ROUTE_KEY_PREFIX)
                        val value = m[stringPreferencesKey(name)] ?: continue
                        val newBody = renamedSoftRouteBody(
                            source.id, body, k.ledgerFrom, k.ledgerTo, k.relFrom, k.relTo, isDir = true,
                        ) ?: continue
                        m[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + newBody)] = value
                        m.remove(stringPreferencesKey(name))
                    }
                }
            }
        }.onFailure { Log.w(TAG, "soft route key migrate fail: " + it.javaClass.simpleName) }
        if (isDir) {
            runCatching {
                uiPrefs.edit { m ->
                    val key = stringPreferencesKey(filesLastDirKey(source.id))
                    val current = m[key] ?: return@edit
                    val normalized = NvPaths.normalize(current)
                    if (!hitsMovedPath(normalized, k.relFrom, isDir = true)) return@edit
                    m[key] = rewrittenPath(normalized, k.relFrom, k.relTo)
                }
            }.onFailure { Log.w(TAG, "files last dir migrate fail: " + it.javaClass.simpleName) }
        }
    }

    /**
     * delete 的 DataStore 路径持有点清理：软解路由键删除（文件精确键 / 目录前缀枚举）；
     * files_last_dir **不动**（设计 §5.2：自愈回落根目录）。[path] 为源内相对路径。
     */
    suspend fun purgePathKeysForDelete(
        source: SourceEntity,
        path: String,
        isDir: Boolean,
        playerPrefs: DataStore<Preferences>,
    ) {
        if (source.type == SourceType.JELLYFIN) return
        val isLocal = source.type == SourceType.LOCAL
        val k = renameKeysOf(source, path, path)
        runCatching {
            playerPrefs.edit { m ->
                if (!isDir) {
                    m.remove(
                        stringPreferencesKey(
                            NvFileOpsPolicy.softRouteKeyOf(
                                softRouteUrlOf(source.id, isLocal, k.ledgerFrom, k.relFrom),
                            ),
                        ),
                    )
                } else {
                    val names = m.asMap().keys.map { it.name }
                        .filter { it.startsWith(SOFT_ROUTE_KEY_PREFIX) }
                    for (name in names) {
                        val body = name.removePrefix(SOFT_ROUTE_KEY_PREFIX)
                        if (softRouteBodyHits(source.id, body, k.ledgerFrom, k.relFrom, isDir = true)) {
                            m.remove(stringPreferencesKey(name))
                        }
                    }
                }
            }
        }.onFailure { Log.w(TAG, "soft route key purge fail: " + it.javaClass.simpleName) }
    }

    // ---------- privacy_rules 前缀迁移/清理（FilesViewModel 原私有实现收口，逻辑逐行保持） ----------

    /**
     * 应用内目录改名（LOCAL 既有口径，NAS 同待遇）的隐私规则迁移：精确命中规则与嵌套子目录
     * 规则整体改写新路径前缀，精确命中同步展示名。加密失败 fail-closed 不动规则（留待扫描
     * 对账）；解不开（BROKEN）不动。日志只带规则 id 与源 id，零路径明文（脱敏口径）。
     */
    suspend fun migratePrivacyRulesForRename(
        cipher: NvPrivacyCipher,
        dao: PrivacyRuleDao,
        sourceId: Long,
        oldDirPath: String,
        newDirPath: String,
        newDisplayName: String,
    ) {
        val oldDir = NvPaths.normalize(oldDirPath)
        val newDir = NvPaths.normalize(newDirPath)
        dao.all().forEach { rule ->
            if (rule.sourceId != sourceId) return@forEach
            val dir = cipher.decrypt(rule.dirCipher)?.let { NvPaths.normalize(it) } ?: return@forEach
            val isSelf = dir == oldDir
            val isUnder = dir.startsWith("$oldDir/")
            if (!isSelf && !isUnder) return@forEach
            val replaced = if (isSelf) newDir else newDir + dir.substring(oldDir.length)
            val dirCipher = cipher.encrypt(replaced) ?: return@forEach   // fail-closed：留待扫描对账
            dao.upsert(rule.copy(
                keyHash = cipher.hmac(replaced),
                dirCipher = dirCipher,
                displayCipher = if (isSelf) (cipher.encrypt(newDisplayName) ?: rule.displayCipher) else rule.displayCipher,
                state = NvPrivacyIndex.STATE_ACTIVE,
            ))
            Log.w(TAG, "NvPrivacy rule migrated by rename: rule=" + rule.id + " source=$sourceId")
        }
    }

    /** 删除目录的级联规则清理：精确 + 嵌套（内存解密段边界匹配）；解不开（BROKEN）不动 fail-closed */
    suspend fun deletePrivacyRulesUnderDir(
        cipher: NvPrivacyCipher,
        dao: PrivacyRuleDao,
        sourceId: Long,
        dirPath: String,
    ) {
        val doomedDir = NvPaths.normalize(dirPath)
        dao.all().forEach { rule ->
            if (rule.sourceId != sourceId) return@forEach
            val dir = cipher.decrypt(rule.dirCipher)?.let { NvPaths.normalize(it) } ?: return@forEach
            if (dir == doomedDir || dir.startsWith("$doomedDir/")) {
                dao.deleteById(rule.id)
                Log.w(TAG, "NvPrivacy rule cascaded (dir deleted): rule=" + rule.id + " source=$sourceId")
            }
        }
    }

    // ---------- 键推导（internal 供单测互锚） ----------

    /**
     * 改名/删除操作的三套键推导（单一推导点，调用方只给源内相对路径——NvFileEntry.path 口径，
     * LOCAL 与 NAS 同形；绝对路径键由本层推导，禁止调用方直喂 abs 造成 media_items 漏匹配）。
     */
    internal data class RenameKeys(
        /** favorites/watch_history 键的 sourceId 半边：LOCAL=null、NAS=source.id（mediaKeyOf 口径） */
        val ledgerSid: Long?,
        /** favorites/watch_history 键空间：LOCAL=绝对路径原串、NAS=源内 normalize 路径 */
        val ledgerFrom: String,
        val ledgerTo: String,
        /** media_items/privacy_rules/scanRoots/excludedDirs/last_dir 共用的源内相对路径空间 */
        val relFrom: String,
        val relTo: String,
    )

    internal fun renameKeysOf(source: SourceEntity, fromPath: String, toPath: String): RenameKeys {
        val relFrom = NvPaths.normalize(fromPath)
        val relTo = NvPaths.normalize(toPath)
        return if (source.type == SourceType.LOCAL) {
            RenameKeys(
                ledgerSid = null,
                ledgerFrom = localAbsOf(source.shareOrPath, relFrom),
                ledgerTo = localAbsOf(source.shareOrPath, relTo),
                relFrom = relFrom,
                relTo = relTo,
            )
        } else {
            RenameKeys(
                ledgerSid = source.id,
                ledgerFrom = relFrom,
                ledgerTo = relTo,
                relFrom = relFrom,
                relTo = relTo,
            )
        }
    }

    /**
     * LOCAL 绝对路径唯一构造式：源根去尾分隔符 + normalize 后的源内路径。与
     * NvPlaybackLauncher.localPath 逐字同构（data 层不 import ui 包，互锚由单测承担）——
     * 播放历史/收藏键写入侧用的就是它，此处不一致即全链断。
     */
    internal fun localAbsOf(sourceRoot: String, normalizedRelPath: String): String =
        sourceRoot.trimEnd('/', '\\') + normalizedRelPath

    /**
     * 命中判定：精确相等（文件/目录条目自身）或目录前缀命中（段边界，from 无尾分隔符——
     * normalize 产物保证）。全键空间（ledger/rel/软解路由）共用。
     */
    internal fun hitsMovedPath(path: String, from: String, isDir: Boolean): Boolean =
        if (isDir) path == from || path.startsWith("$from/") else path == from

    /** 命中项新路径：精确=to；子级=to 前缀拼接原尾段（含前导 '/'；无段粘连，from 前缀口径保证） */
    internal fun rewrittenPath(old: String, from: String, to: String): String =
        if (old == from) to else to + old.substring(from.length)

    /**
     * 软解路由键体的播放地址原串（NvFileOpsPolicy.softRouteKeyOf 的输入）：
     * NAS = novax://<id> + Uri.encode(normalize(rel), "/")（NvPlaybackLauncher.novaxUrl /
     * FilesViewModel.playUrl 同构）；LOCAL = 绝对路径原串（ledger 键空间）。
     */
    internal fun softRouteUrlOf(sourceId: Long, isLocal: Boolean, ledgerPath: String, relPath: String): String =
        if (isLocal) {
            ledgerPath
        } else {
            NvFileOpsPolicy.novaxUrlBody(sourceId, Uri.encode(NvPaths.normalize(relPath), "/"))
        }

    /**
     * 软解路由键体是否命中删除范围（目录前缀枚举用）：NAS 形态（novax://<sid> + 编码路径）与
     * LOCAL 形态（绝对路径原串）两口径。编码串前缀匹配段安全：Uri.encode 逐字符独立映射且
     * '/' 恒保留，编码产物中 '/' 只可能来自输入 '/'（'%' 自身编码为 %25），故段边界不漂移。
     * 外部 URL / content:// 等其他键形态不牵连。
     */
    internal fun softRouteBodyHits(sourceId: Long, keyBody: String, ledgerFrom: String, relFrom: String, isDir: Boolean): Boolean {
        val novaxPrefix = "novax://" + sourceId
        return when {
            keyBody.startsWith(novaxPrefix) -> {
                val encPath = keyBody.substring(novaxPrefix.length)
                // sid 段边界防御：sid 后必跟 '/' 开头的编码路径，"novax://5" 前缀不咬 "novax://55/x"
                encPath.startsWith("/") && hitsMovedPath(encPath, Uri.encode(NvPaths.normalize(relFrom), "/"), isDir)
            }
            keyBody.startsWith("/") -> hitsMovedPath(keyBody, ledgerFrom, isDir)
            else -> false
        }
    }

    /**
     * 软解路由键体的改名/移动重写（目录枚举分支用；文件走 planSoftRouteKeyRename 键对）：
     * 命中 → 新键体（NAS=前缀+新编码路径、LOCAL=新绝对路径）；未命中/他源/外部形态 → null。
     * 子级尾段在两侧同为已编码/原串形态，直接拼接（encode 逐字符映射 → 拼接性质成立）。
     */
    internal fun renamedSoftRouteBody(
        sourceId: Long,
        keyBody: String,
        ledgerFrom: String,
        ledgerTo: String,
        relFrom: String,
        relTo: String,
        isDir: Boolean,
    ): String? {
        val novaxPrefix = "novax://" + sourceId
        if (keyBody.startsWith(novaxPrefix)) {
            val encPath = keyBody.substring(novaxPrefix.length)
            if (!encPath.startsWith("/")) return null
            val encFrom = Uri.encode(NvPaths.normalize(relFrom), "/")
            val encTo = Uri.encode(NvPaths.normalize(relTo), "/")
            return when {
                encPath == encFrom -> novaxPrefix + encTo
                isDir && encPath.startsWith("$encFrom/") -> novaxPrefix + encTo + encPath.substring(encFrom.length)
                else -> null
            }
        }
        if (keyBody.startsWith("/")) {
            return when {
                keyBody == ledgerFrom -> ledgerTo
                isDir && keyBody.startsWith("$ledgerFrom/") -> ledgerTo + keyBody.substring(ledgerFrom.length)
                else -> null
            }
        }
        return null
    }

    // ---------- 表级迁移内核（事务内） ----------

    private suspend fun migrateFavorites(dao: FavoriteDao, cipher: NvPrivacyCipher, k: RenameKeys, isDir: Boolean) {
        val hmacFrom = cipher.hmac(k.ledgerFrom)
        for (row in dao.allForKey(k.ledgerSid)) {
            if (row.pathCipher == null) {
                // 明文行：原 path 键（LOCAL=abs、NAS=rel）
                if (!hitsMovedPath(row.path, k.ledgerFrom, isDir)) continue
                insertMigrated(dao, k.ledgerSid, row, rewrittenPath(row.path, k.ledgerFrom, k.ledgerTo))
            } else {
                // 密文行（path=HMAC(旧路径)、pathCipher=路径密文）：条目自身经 hash 键精确识别
                // （HMAC 确定性——文件改名无需解密即可确证归属）；目录嵌套子级须解密 pathCipher
                // 反解明文键后前缀匹配（HMAC 无前缀性）。
                val hmacHit = row.path == hmacFrom
                val plain = NvFavoriteCipherRows.plainPath(cipher, row)
                val plainHit = plain != null && hitsMovedPath(plain, k.ledgerFrom, isDir)
                if (!hmacHit && !plainHit) {
                    if (plain == null) {
                        Log.w(TAG, "ledger favorite cipher unreadable: left untouched (unverifiable) sid=" + k.ledgerSid)
                    }
                    continue
                }
                if (plain == null) {
                    // 归属已确证而解不开 → 删除（fail-closed，简报口径：不留旧键幽灵、绝不外露）
                    dao.deleteById(row.id)
                    Log.w(TAG, "ledger favorite cipher undecryptable: deleted (fail-closed)")
                    continue
                }
                val newPlain = rewrittenPath(plain, k.ledgerFrom, k.ledgerTo)
                val newPathCipher = cipher.encrypt(newPlain)
                if (newPathCipher == null) {
                    // 重加密失败（Keystore 不可用）→ 删除：不可迁移的密文行留旧键即幽灵行
                    dao.deleteById(row.id)
                    Log.w(TAG, "ledger favorite cipher re-encrypt fail: deleted (fail-closed)")
                    continue
                }
                // title 密文原样保留（简报口径）；insertMigrated 的 pathCipher 默认参数会带旧值，
                // 此处显式传新密文
                insertMigrated(dao, k.ledgerSid, row, cipher.hmac(newPlain), newPathCipher)
            }
        }
    }

    private suspend fun migrateHistory(dao: WatchHistoryDao, cipher: NvPrivacyCipher, k: RenameKeys, isDir: Boolean) {
        val hmacFrom = cipher.hmac(k.ledgerFrom)
        for (row in dao.allForKey(k.ledgerSid)) {
            if (row.pathCipher == null) {
                if (!hitsMovedPath(row.path, k.ledgerFrom, isDir)) continue
                insertMigrated(dao, k.ledgerSid, row, rewrittenPath(row.path, k.ledgerFrom, k.ledgerTo))
            } else {
                val hmacHit = row.path == hmacFrom
                val plain = NvHistoryCipherRows.plainPath(cipher, row)
                val plainHit = plain != null && hitsMovedPath(plain, k.ledgerFrom, isDir)
                if (!hmacHit && !plainHit) {
                    if (plain == null) {
                        Log.w(TAG, "ledger history cipher unreadable: left untouched (unverifiable) sid=" + k.ledgerSid)
                    }
                    continue
                }
                if (plain == null) {
                    dao.deleteById(row.id)
                    Log.w(TAG, "ledger history cipher undecryptable: deleted (fail-closed)")
                    continue
                }
                val newPlain = rewrittenPath(plain, k.ledgerFrom, k.ledgerTo)
                val newPathCipher = cipher.encrypt(newPlain)
                if (newPathCipher == null) {
                    dao.deleteById(row.id)
                    Log.w(TAG, "ledger history cipher re-encrypt fail: deleted (fail-closed)")
                    continue
                }
                insertMigrated(dao, k.ledgerSid, row, cipher.hmac(newPlain), newPathCipher)
            }
        }
    }

    /** 迁移落行（favorites）：UNIQUE 碰撞 = 先 DAO 删目标行再插入改写行（保原 id 与其余列） */
    private suspend fun insertMigrated(
        dao: FavoriteDao,
        ledgerSid: Long?,
        row: FavoriteEntity,
        newPath: String,
        newPathCipher: String? = row.pathCipher,
    ) {
        dao.findByKey(ledgerSid, newPath)?.let { target ->
            if (target.id != row.id) dao.deleteById(target.id)
        }
        dao.insert(row.copy(path = newPath, pathCipher = newPathCipher))
    }

    /** 迁移落行（watch_history）：同上 */
    private suspend fun insertMigrated(
        dao: WatchHistoryDao,
        ledgerSid: Long?,
        row: WatchHistoryEntity,
        newPath: String,
        newPathCipher: String? = row.pathCipher,
    ) {
        dao.findByKey(ledgerSid, newPath)?.let { target ->
            if (target.id != row.id) dao.deleteById(target.id)
        }
        dao.insert(row.copy(path = newPath, pathCipher = newPathCipher))
    }

    /**
     * media_items 迁移：键 = (sourceId 非空, 源内相对路径)——NAS 原样前缀改写；存量行已
     * normalize（扫描入库口径），命中判定前仍兜底 normalize 一次。只改 path 键列（其余列
     * 原样保留，见类 kdoc「明确不动清单」）。
     */
    private suspend fun migrateMediaItems(dao: MediaItemDao, sourceId: Long, k: RenameKeys, isDir: Boolean) {
        for (stored in dao.allPaths(sourceId)) {
            val normalized = NvPaths.normalize(stored)
            if (!hitsMovedPath(normalized, k.relFrom, isDir)) continue
            val row = dao.findByKey(sourceId, stored) ?: continue
            val newRel = rewrittenPath(normalized, k.relFrom, k.relTo)
            dao.findByKey(sourceId, newRel)?.let { target ->
                if (target.id != row.id) dao.deleteById(target.id)
            }
            dao.upsertAll(listOf(row.copy(path = newRel)))
        }
    }

    /**
     * sources.scanRoots / excludedDirs JSON 前缀改写 + 整行回写（无命中不重编码不回写）。
     * T3-P2-2 移交项销点：回写基于 **getById 重读的库内最新行**，不信任调用方传入的
     * [source] 整行——传参行在连接/浏览/向导链路中可能已 stale（改昵称/改扫根后未重新读取），
     * 整行回写会把 stale 列覆盖回库；键推导（type/shareOrPath/id）不受影响仍用传参行
     * （三者在写操作期间不变）。库内行已不存在（删源竞态）→ 跳过回写。
     */
    private suspend fun rewriteSourcePathColumns(dao: SourceDao, source: SourceEntity, k: RenameKeys, isDelete: Boolean) {
        val fresh = dao.getById(source.id) ?: return
        val newRoots = ScanRoots.rewritePathsInJson(fresh.scanRoots, k.relFrom, k.relTo, isDelete)
        val newExcluded = ScanRoots.rewritePathsInJson(fresh.excludedDirs, k.relFrom, k.relTo, isDelete)
        if (newRoots != fresh.scanRoots || newExcluded != fresh.excludedDirs) {
            // rewritePathsInJson 契约：全删 → null（列写 null=回退扫根，绝不以 DISABLED 兜底）
            dao.update(fresh.copy(scanRoots = newRoots, excludedDirs = newExcluded))
        }
    }

    // ---------- 表级清理内核（wipe block 内，DAO-only） ----------

    private suspend fun purgeFavorites(dao: FavoriteDao, cipher: NvPrivacyCipher, k: RenameKeys, isDir: Boolean) {
        // 条目自身：hash+plain 双口径精确删（NvFavoriteDirect.removeIn internal 复用）
        NvFavoriteDirect.removeIn(dao, cipher, k.ledgerSid, k.ledgerFrom)
        if (!isDir) return
        val hmacFrom = cipher.hmac(k.ledgerFrom)
        for (row in dao.allForKey(k.ledgerSid)) {
            val plain = when {
                row.pathCipher == null -> row.path
                row.path == hmacFrom -> null            // 条目自身行已由双口径删除
                else -> NvFavoriteCipherRows.plainPath(cipher, row) ?: continue   // 解不开：无法判定归属 → 不动（保守）
            } ?: continue
            if (hitsMovedPath(plain, k.ledgerFrom, isDir = true)) {
                NvFavoriteDirect.removeIn(dao, cipher, k.ledgerSid, plain)
            }
        }
    }

    private suspend fun purgeHistory(dao: WatchHistoryDao, cipher: NvPrivacyCipher, k: RenameKeys, isDir: Boolean) {
        // markUnwatchedIn = 双口径删 + 会话内进度记忆清除（NvHistoryDirect internal 复用）
        NvHistoryDirect.markUnwatchedIn(dao, cipher, k.ledgerSid, k.ledgerFrom)
        if (!isDir) return
        val hmacFrom = cipher.hmac(k.ledgerFrom)
        for (row in dao.allForKey(k.ledgerSid)) {
            val plain = when {
                row.pathCipher == null -> row.path
                row.path == hmacFrom -> null
                else -> NvHistoryCipherRows.plainPath(cipher, row) ?: continue
            } ?: continue
            if (hitsMovedPath(plain, k.ledgerFrom, isDir = true)) {
                NvHistoryDirect.markUnwatchedIn(dao, cipher, k.ledgerSid, plain)
            }
        }
    }

    private suspend fun purgeMediaItems(dao: MediaItemDao, sourceId: Long, k: RenameKeys, isDir: Boolean) {
        for (stored in dao.allPaths(sourceId)) {
            if (!hitsMovedPath(NvPaths.normalize(stored), k.relFrom, isDir)) continue
            val row = dao.findByKey(sourceId, stored) ?: continue
            row.thumbnailPath?.let { path -> runCatching { File(path).delete() } }
            // DAO 删除：InvalidationTracker 广播随 DAO 删除照常发射（wipe 内禁 execSQL 的核心）
            dao.deleteById(row.id)
        }
    }
}
