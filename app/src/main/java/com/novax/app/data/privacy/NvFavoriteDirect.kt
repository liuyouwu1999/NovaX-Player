package com.novax.app.data.privacy

import android.util.Log
import androidx.room.withTransaction
import com.novax.app.data.db.FavoriteDao
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb

/**
 * 收藏旁路写点/删除的统一收口（隐私计划 Task 9 修复轮 1，规格 §3.5 favorites 同口径落盘）。
 *
 * 与历史三分口径（SKIP/CIPHER/PLAIN）不同，收藏只有 PLAIN/CIPHER 二态：
 * **无痕不拦收藏**（无痕只管"播放记录"，收藏是用户主动动作）；CIPHER ⇔ 命中锁规则——
 * 已解锁与否不参与判定（解锁态若写明文，重锁后即明文残留，违背零明文落盘）。
 *
 * 查重/删除一律 hash+plain 双口径（密文行在 hash 键上、明文/遗留行在原 path 键上），
 * 防同一内容明文+密文两行并存。密文行的展示/过滤归 Task 14。
 */
object NvFavoriteDirect {

    private const val TAG = "NvPrivacyFavorite"

    // KeystoreCipher 为进程级单例对象，与 NvPrivacyAccess 内部同一实例
    private val CIPHER: NvPrivacyCipher = NvPrivacyCrypto.keystoreCipher()

    /**
     * 收藏写口径判定（internal 抽 [NvPrivacyIndex] 直测——Access 构造私有，JVM 不可 fake）：
     * 命中规则里任一 lockEnabled 即密文；index 未就绪/无命中/无锁规则（无痕-only）→ 明文。
     */
    internal fun cipherRequired(index: NvPrivacyIndex?, sourceId: Long?, path: String): Boolean {
        index ?: return false
        val covering = index.ruleIdsCovering(sourceId, path)
        if (covering.isEmpty()) return false
        val lockIds = index.views().filter { it.lockEnabled }.mapTo(HashSet()) { it.id }
        return covering.any { it in lockIds }
    }

    /**
     * 收藏 toggle：双键查重（明文键 → hash 键）→ 查有删 / 查无插（锁命中插 hash 键密文行）。
     * [base] 恒传明文形态（path/title 明文）。返回操作后是否已收藏；fail-closed 加密失败不写。
     * 终审 C2：密文口径先经 LOCAL 反解（(null, 绝对路径) → 归属源相对路径），存储键仍按
     * [base] 原样（(null, abs) 行，与 T13 迁移同形态）。
     */
    suspend fun toggle(db: MediaDb, access: NvPrivacyAccess?, base: FavoriteEntity): Boolean = try {
        val (sid, p) = access?.resolveViewPath(base.sourceId, base.path) ?: (base.sourceId to base.path)
        db.withTransaction {
            toggleIn(db.favoriteDao(), CIPHER, cipherRequired(access?.index, sid, p), base)
        }
    } catch (t: Throwable) {
        Log.w(TAG, "NvPrivacy favorite toggle fail: ${t.javaClass.simpleName}")
        false
    }

    /**
     * 仅加入（批量收藏用）：任一形态已存在 → false 跳过（防明文+密文两行并存）；插入成功 → true。
     * 密文口径 LOCAL 反解同 [toggle]。
     */
    suspend fun addIfAbsent(db: MediaDb, access: NvPrivacyAccess?, base: FavoriteEntity): Boolean = try {
        val (sid, p) = access?.resolveViewPath(base.sourceId, base.path) ?: (base.sourceId to base.path)
        db.withTransaction {
            addIfAbsentIn(db.favoriteDao(), CIPHER, cipherRequired(access?.index, sid, p), base)
        }
    } catch (t: Throwable) {
        Log.w(TAG, "NvPrivacy favorite addIfAbsent fail: ${t.javaClass.simpleName}")
        false
    }

    /** 取消收藏/级联清理：hash+plain 双口径删（明文行与密文行都清） */
    suspend fun remove(db: MediaDb, access: NvPrivacyAccess?, sourceId: Long?, path: String) = try {
        db.withTransaction { removeIn(db.favoriteDao(), CIPHER, sourceId, path) }
    } catch (t: Throwable) {
        Log.w(TAG, "NvPrivacy favorite remove fail: ${t.javaClass.simpleName}")
    }

    /**
     * sizeBytes 懒自气回填（收藏页与NAS文件管理 T6 复审移交项，文件页列目录懒自愈消费）：
     * 锁定内容收藏行的存储键是 HMAC(path)——HMAC 计算收口在本层（VM 不持密钥口径，直调
     * updateSizeBytes 命中不了密文行），本封装按明文键 + hash 键各回填一次（未命中零行更新
     * 静默放过，DAO 口径与 [com.novax.app.data.db.FavoriteDao.updateSizeBytes] 一致）。
     * [sizeBytes] 为 null 不写（防把已知大小清掉；调用方只对「行缺 size 且列表自带 size」回填）。
     */
    suspend fun backfillSize(db: MediaDb, sourceId: Long?, path: String, sizeBytes: Long?) {
        if (sizeBytes == null) return
        try {
            db.withTransaction {
                val dao = db.favoriteDao()
                dao.updateSizeBytes(sourceId, path, sizeBytes)                 // 明文行
                dao.updateSizeBytes(sourceId, CIPHER.hmac(path), sizeBytes)    // 密文行（hash 键）
            }
        } catch (t: Throwable) {
            Log.w(TAG, "NvPrivacy favorite backfillSize fail: ${t.javaClass.simpleName}")
        }
    }

    /**
     * sizeBytes 懒回填·只填缺值行（收藏页与NAS文件管理 T4 懒治理）：同 [backfillSize] 但
     * DAO 走 `sizeBytes IS NULL` 守卫——调用方按列表行盲调（VM 不知道哪行缺值），已有
     * 快照的行不被覆盖；明文 + hash 双口径，单事务批量完成。
     */
    suspend fun backfillSizeIfAbsent(db: MediaDb, sourceId: Long?, path: String, sizeBytes: Long) {
        // 口径与 toggleFavorite 落库一致：列表行自带 size 原样快照（0 字节文件是合法已知值）
        try {
            db.withTransaction {
                val dao = db.favoriteDao()
                dao.updateSizeBytesIfNull(sourceId, path, sizeBytes)                 // 明文行
                dao.updateSizeBytesIfNull(sourceId, CIPHER.hmac(path), sizeBytes)    // 密文行（hash 键）
            }
        } catch (t: Throwable) {
            Log.w(TAG, "NvPrivacy favorite backfillSizeIfAbsent fail: ${t.javaClass.simpleName}")
        }
    }

    /**
     * 存量误标目录收藏懒治理（收藏页与NAS文件管理 T4，设计 §5.4）：把 [dirPaths] 命中的
     * 收藏行 kind 统一改写为 FOLDER（旧版长按目录收藏落库 kind=MOVIE 的存量行，浏览到即
     * 自愈）。HMAC 收口在本层——明文键 + hash 键各改写一遍，锁定内容的密文目录收藏行
     * （存储键=HMAC）同样被治理，VM 不持密钥口径。未命中零行更新静默放过；kind 已是
     * FOLDER 的行为等值写（幂等无害）。单事务批量完成（一次列目录一批）。
     */
    suspend fun rekindFoldersBatch(db: MediaDb, sourceId: Long?, dirPaths: List<String>) {
        if (dirPaths.isEmpty()) return
        try {
            // Keystore HMAC 逐目录计算在事务外先做（复审 P3-3：目录多时事务线程被拖长）。
            // 必须显式切后台（复审 P1-A）：唯一调用方 viewModelScope.launch 默认 Main.immediate，
            // KeystoreCipher.hmac 每次 KeyStore.load/getKey/Mac.init——N 个目录 = 主线程 N 次
            // Keystore 往返（数百子目录可到秒级卡顿）；测试 fake cipher 为软算法暴露不了。
            val hashed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                dirPaths.map { CIPHER.hmac(it) }
            }
            db.withTransaction {
                val dao = db.favoriteDao()
                dao.updateKindForPaths(sourceId, dirPaths, FavoriteEntity.KIND_FOLDER)     // 明文行
                dao.updateKindForPaths(sourceId, hashed, FavoriteEntity.KIND_FOLDER)       // 密文行（hash 键）
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "NvPrivacy favorite rekindFolders fail: ${t.javaClass.simpleName}")
        }
    }

    // ── internal 核心（dao/cipher 注入，JVM 直测；MediaDb 不进单测） ──

    internal suspend fun toggleIn(
        dao: FavoriteDao,
        cipher: NvPrivacyCipher,
        ciphered: Boolean,
        base: FavoriteEntity,
    ): Boolean {
        val existing = dao.findByKey(base.sourceId, base.path)
            ?: dao.findByKey(base.sourceId, cipher.hmac(base.path))
        if (existing != null) {
            // 按命中行自身键删（明文行删明文键、密文行删 hash 键）；若明文+hash 异常并存，下次 toggle 再收余行
            dao.deleteByKey(existing.sourceId, existing.path)
            return false
        }
        return insertC(dao, cipher, ciphered, base)
    }

    internal suspend fun addIfAbsentIn(
        dao: FavoriteDao,
        cipher: NvPrivacyCipher,
        ciphered: Boolean,
        base: FavoriteEntity,
    ): Boolean {
        val existing = dao.findByKey(base.sourceId, base.path)
            ?: dao.findByKey(base.sourceId, cipher.hmac(base.path))
        if (existing != null) return false
        return insertC(dao, cipher, ciphered, base)
    }

    internal suspend fun removeIn(dao: FavoriteDao, cipher: NvPrivacyCipher, sourceId: Long?, path: String) {
        dao.deleteByKey(sourceId, path)                    // 明文行
        dao.deleteByKey(sourceId, cipher.hmac(path))       // 密文行（hash 键）
    }

    private suspend fun insertC(
        dao: FavoriteDao,
        cipher: NvPrivacyCipher,
        ciphered: Boolean,
        base: FavoriteEntity,
    ): Boolean {
        val row = if (ciphered) {
            NvFavoriteCipherRows.cipherRow(cipher, base) ?: run {
                Log.w(TAG, "NvPrivacy favorite cipher fail-closed: write skipped")
                return false
            }
        } else {
            base
        }
        dao.insert(row)
        return true
    }
}
