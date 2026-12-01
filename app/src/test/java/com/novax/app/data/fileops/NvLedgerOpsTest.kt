package com.novax.app.data.fileops

import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.NvPaths
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.MediaItemEntity
import com.novax.app.data.db.MediaKind
import com.novax.app.data.db.PrivacyRuleEntity
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.db.WatchHistoryEntity
import com.novax.app.data.db.WatchKind
import com.novax.app.data.privacy.NvFavoriteCipherRows
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvFavoriteDirect
import com.novax.app.data.privacy.NvHistoryCipherRows
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import com.novax.app.data.scanner.ScanRoots
import com.novax.app.player.SOFT_ROUTE_KEY_PREFIX
import com.novax.app.ui.home.NvPlaybackLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 收藏页与NAS文件管理 T3：账本迁移/清理统一函数测试锚（Robolectric in-memory Room + 临时目录，
 * 参照 FilesViewModelKeepExistingEndToEndTest / FilesFavoriteWriteRobolectricTest 姿势）。
 *
 * 覆盖（简报测试锚全落）：
 * - NAS rename：favorites/watch_history/media_items 行键迁移（含子级前缀、media_items 相对路径）；
 * - LOCAL rename：abs→rel 转换正确（root≠"/" 源——旧 cascadePurgeLocalKeys abs 直喂
 *   media_items 的隐性漏匹配回归锚）；
 * - 密文行：hash 键迁移 + pathCipher 重加密 + title 密文原样；解不开→删除（hash 命中 fail-closed）；
 *   目录枚举中解不开→无法判定归属→不动（保守口径，kdoc 注明）；
 * - UNIQUE 碰撞：删目标行再改写、三表账本单行、事务不炸；
 * - wipe 后 Flow 发射：删除后 favoriteDao.observeAll 有发射（InvalidationTracker 实证，
 *   wipe 内 DAO-only 红线）；
 * - scanRoots/excludedDirs 回写（rename 改写 / delete 全删→null / DISABLED 透传 / excludedDirs 清空形态）；
 * - softroute 键：NAS encode 形态 + LOCAL 形态迁移、delete 删键、外部/他源键不牵连；
 * - files_last_dir 目录前缀改写、文件与 delete 不动；
 * - privacy_rules 迁移/清理回归（既有口径，收口后行为逐行保持）；
 * - 在播键判定纯函数；backfillSize 封装（VM 不算 HMAC，密文行走 hash 键）。
 *
 * 收藏页与NAS文件管理 T4 销项增补：
 * - P2-2 回归锚：sources 两列回写按 getById 重读（stale 传参行不整行回写）；
 * - P2-5：解密好 / encrypt 返 null → 重加密失败按删分支；
 * - T3-P2-6：isWriteTargetPlaying 精确 + 目录子级判定；
 * - 在播键反解 playingKeyOfSpecUrl（playUrl 逆形：NAS novax 编码/LOCAL abs/边界不猜）。
 *
 * 加密环境：Robolectric 无 AndroidKeyStore——注入固定密钥软算法 cipher（可加可解，坏密文
 * 返 null 与生产 fail-closed 语义一致）；backfillSize 用例走 NvFavoriteCipherTestSeam 换入
 * （NvFavoriteDirect.CIPHER 为进程单例，@After 还原防跨类污染，仓内既有姿势）。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class NvLedgerOpsTest {

    private val encKey = SecretKeySpec(ByteArray(32) { 0x11 }, "AES")
    private val macKey = SecretKeySpec(ByteArray(32) { (it + 0x22).toByte() }, "HmacSHA256")

    private fun b64(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)

    /** 固定密钥软算法（AES/GCM + HmacSHA256），可加可解；坏密文/前缀不符 → null（fail-closed 同生产） */
    private val cipher = object : NvPrivacyCipher {
        override fun encrypt(plain: String): String? = runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, encKey)
            NvPrivacyCrypto.CIPHER_PREFIX + b64(c.iv) + ":" +
                b64(c.doFinal(plain.toByteArray(Charsets.UTF_8)))
        }.getOrNull()

        override fun decrypt(cipherText: String): String? = runCatching {
            require(cipherText.startsWith(NvPrivacyCrypto.CIPHER_PREFIX))
            val parts = cipherText.removePrefix(NvPrivacyCrypto.CIPHER_PREFIX).split(":")
            require(parts.size == 2)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, encKey, GCMParameterSpec(128, java.util.Base64.getDecoder().decode(parts[0])))
            String(c.doFinal(java.util.Base64.getDecoder().decode(parts[1])), Charsets.UTF_8)
        }.getOrNull()

        override fun hmac(plain: String): String =
            Mac.getInstance("HmacSHA256").run {
                init(macKey)
                doFinal(plain.toByteArray(Charsets.UTF_8))
            }.joinToString("") { "%02x".format(it) }
    }

    private lateinit var db: MediaDb

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var playerStore: DataStore<Preferences>
    private lateinit var uiStore: DataStore<Preferences>
    private val dsScopes = mutableListOf<CoroutineScope>()

    /** NvFavoriteDirect.backfillSize 用例的进程单例 cipher 换缝（用后还原） */
    private var seamOriginal: NvPrivacyCipher? = null

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MediaDb::class.java,
        ).allowMainThreadQueries().build()
        playerStore = newDataStore("player_t3.preferences_pb")
        uiStore = newDataStore("ui_t3.preferences_pb")
    }

    @After
    fun tearDown(): Unit = runBlocking {
        seamOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
        seamOriginal = null
        db.close()
        dsScopes.forEach { it.cancel() }
        dsScopes.clear()
        Unit
    }

    private fun newDataStore(name: String): DataStore<Preferences> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dsScopes += scope
        return PreferenceDataStoreFactory.create(scope = scope) {
            File(tmp.root, name)
        }
    }

    // ---- 夹具（实体构造全字段显式，防默认值漂移） ----

    private fun sourceEntity(type: SourceType, id: Long, shareOrPath: String = "") =
        SourceEntity(id = id, type = type, nickname = "src" + id, shareOrPath = shareOrPath)

    private fun favorite(sid: Long?, path: String, title: String = "t") =
        FavoriteEntity(sourceId = sid, path = path, title = title, kind = WatchKind.MOVIE.name, addedAt = 1L)

    private fun history(sid: Long?, path: String, title: String = "t", positionMs: Long = 1_000L) =
        WatchHistoryEntity(
            sourceId = sid, sourceType = SourceType.WEBDAV.name, path = path, title = title,
            kind = WatchKind.MOVIE.name, positionMs = positionMs, durationMs = 60_000L, watchedAt = 1L,
        )

    private fun mediaItem(sid: Long, path: String, thumbnailPath: String? = null) =
        MediaItemEntity(
            sourceId = sid, path = path, name = "n", nameLower = "n",
            sizeBytes = 100L, mtimeMs = 7L, kind = MediaKind.MOVIE, addedAt = 1L,
            thumbnailPath = thumbnailPath,
        )

    private fun rule(sid: Long, dir: String, lockEnabled: Boolean = true) =
        PrivacyRuleEntity(
            sourceId = sid, keyHash = cipher.hmac(dir), dirCipher = cipher.encrypt(dir)!!,
            displayCipher = cipher.encrypt(NvPaths.fileNameOf(dir)) ?: "",
            lockEnabled = lockEnabled, incognitoEnabled = !lockEnabled, createdAt = 1L,
        )

    /** 密文形态收藏行（path=HMAC(plainPath)、pathCipher=路径密文、title 密文） */
    private fun cipherFavorite(sid: Long, plainPath: String, title: String = "锁名") =
        NvFavoriteCipherRows.cipherRow(cipher, favorite(sid, plainPath, title))!!

    private fun cipherHistory(sid: Long, plainPath: String, title: String = "锁名") =
        NvHistoryCipherRows.cipherRow(cipher, history(sid, plainPath, title))!!

    private fun absOf(root: String, rel: String): String =
        NvLedgerOps.localAbsOf(root, NvPaths.normalize(rel))

    private fun novaxBody(sid: Long, rel: String): String =
        "novax://" + sid + Uri.encode(NvPaths.normalize(rel), "/")

    private suspend fun putSoft(store: DataStore<Preferences>, keyBody: String, value: String) {
        store.edit { it[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + keyBody)] = value }
    }

    private suspend fun softValue(store: DataStore<Preferences>, keyBody: String): String? =
        store.data.first()[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + keyBody)]

    private suspend fun uiLastDir(sid: Long): String? =
        uiStore.data.first()[stringPreferencesKey(NvLedgerOps.filesLastDirKey(sid))]

    // ---- 1. NAS rename：三表键迁移（含子级前缀、media_items 相对路径） ----

    @Test
    fun `nas目录改名_三表键迁移含子级前缀_mediaItems相对路径直连`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        db.favoriteDao().insert(favorite(1L, "/Movies"))
        db.favoriteDao().insert(favorite(1L, "/Movies/a.mkv"))
        db.favoriteDao().insert(favorite(1L, "/Other/keep.mkv"))
        db.watchHistoryDao().insert(history(1L, "/Movies/a.mkv", positionMs = 5_000L))
        db.watchHistoryDao().insert(history(1L, "/Other/keep.mkv"))
        val miOld = mediaItem(1L, "/Movies/a.mkv")
        val miChild = mediaItem(1L, "/Movies/sub/b.mkv")
        val miKeep = mediaItem(1L, "/Other/c.mkv")
        db.mediaItemDao().upsertAll(listOf(miOld, miChild, miKeep))
        // @Upsert 不回填自增 id——行 id 以落库回读为准（迁移须保留原 id）
        val savedMiOld = db.mediaItemDao().findByKey(1L, "/Movies/a.mkv")!!

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/Movies", "/Films", isDir = true)

        // favorites：自身 + 子级前缀全部迁移，行内其余列（title/kind/addedAt）原样
        val favs = db.favoriteDao().allForKey(1L).associateBy { it.path }
        assertTrue(favs.containsKey("/Films"))
        assertTrue(favs.containsKey("/Films/a.mkv"))
        assertTrue(favs.containsKey("/Other/keep.mkv"))
        assertEquals(3, favs.size)
        assertEquals("t", favs.getValue("/Films/a.mkv").title)
        // history：迁移 + sourceType 列原样保留
        val hist = db.watchHistoryDao().findByKey(1L, "/Films/a.mkv")!!
        assertEquals(5_000L, hist.positionMs)
        assertEquals(SourceType.WEBDAV.name, hist.sourceType)
        assertNull(db.watchHistoryDao().findByKey(1L, "/Movies/a.mkv"))
        assertNotNull2(db.watchHistoryDao().findByKey(1L, "/Other/keep.mkv"))
        // media_items：源内相对路径键直连命中（NAS 键空间 rel==ledger），id 保留
        val miDao = db.mediaItemDao()
        val moved = miDao.findByKey(1L, "/Films/a.mkv")!!
        assertEquals(savedMiOld.id, moved.id)
        assertNotNull2(miDao.findByKey(1L, "/Other/c.mkv"))
        assertEquals(listOf("/Films/a.mkv", "/Films/sub/b.mkv", "/Other/c.mkv").sorted(), miDao.allPaths(1L).sorted())
        assertNull(miDao.findByKey(1L, "/Movies/a.mkv"))
    }

    // ---- 2. LOCAL rename：abs→rel（root≠"/" 回归锚：旧实现 abs 直喂 media_items 查不到） ----

    @Test
    fun `local文件改名_absToRel_mediaItems按相对路径命中_root非斜杠回归锚`() = runBlocking {
        val root = "/storage/emulated/0/Movies"
        val source = sourceEntity(SourceType.LOCAL, 2L, shareOrPath = root)
        // favorites/history 落库键 = (null, 绝对路径)（mediaKeyOf 口径）
        db.favoriteDao().insert(favorite(null, absOf(root, "/a.mkv"), title = "localFav"))
        db.watchHistoryDao().insert(history(null, absOf(root, "/a.mkv")))
        // media_items 落库键 = (sourceId, 源内相对路径)——旧 cascade 直喂 abs 恒漏匹配
        db.mediaItemDao().upsertAll(listOf(mediaItem(2L, "/a.mkv")))
        val savedMi = db.mediaItemDao().findByKey(2L, "/a.mkv")!!

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/a.mkv", "/b.mkv", isDir = false)

        assertEquals("localFav", db.favoriteDao().findByKey(null, absOf(root, "/b.mkv"))!!.title)
        assertNull(db.favoriteDao().findByKey(null, absOf(root, "/a.mkv")))
        assertNotNull2(db.watchHistoryDao().findByKey(null, absOf(root, "/b.mkv")))
        // 回归锚：media_items 按 (2, "/b.mkv") 相对路径命中，行 id/size/mtime 锚不动
        val moved = db.mediaItemDao().findByKey(2L, "/b.mkv")!!
        assertEquals(savedMi.id, moved.id)
        assertEquals(100L, moved.sizeBytes)
        assertEquals(7L, moved.mtimeMs)
        assertNull(db.mediaItemDao().findByKey(2L, "/a.mkv"))
    }

    @Test
    fun `local目录改名_嵌套子级abs键与rel键跟随`() = runBlocking {
        val root = "/storage/emulated/0/视频"
        val source = sourceEntity(SourceType.LOCAL, 3L, shareOrPath = root)
        db.favoriteDao().insert(favorite(null, absOf(root, "/series/a.mkv")))
        db.favoriteDao().insert(favorite(null, absOf(root, "/series/sub/b.mkv")))
        db.favoriteDao().insert(favorite(null, absOf(root, "/keep/c.mkv")))
        db.watchHistoryDao().insert(history(null, absOf(root, "/series/a.mkv")))
        db.mediaItemDao().upsertAll(listOf(mediaItem(3L, "/series/a.mkv"), mediaItem(3L, "/series/sub/b.mkv")))

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/series", "/剧集", isDir = true)

        assertTrue(db.favoriteDao().allForKey(null).map { it.path }.containsAll(
            listOf(absOf(root, "/剧集/a.mkv"), absOf(root, "/剧集/sub/b.mkv"), absOf(root, "/keep/c.mkv")),
        ))
        assertEquals(3, db.favoriteDao().allForKey(null).size)
        assertNotNull2(db.watchHistoryDao().findByKey(null, absOf(root, "/剧集/a.mkv")))
        assertEquals(
            listOf("/剧集/a.mkv", "/剧集/sub/b.mkv").sorted(),
            db.mediaItemDao().allPaths(3L).sorted(),
        )
    }

    // ---- 3. 密文行：hash 键迁移 + pathCipher 重加密 + title 原样；解不开 fail-closed ----

    @Test
    fun `密文行迁移_hash键改写_pathCipher重加密_title密文原样`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        val favRow = cipherFavorite(1L, "/Movies/a.mkv", title = "片名密文前")
        db.favoriteDao().insert(favRow)
        val histRow = cipherHistory(1L, "/Movies/a.mkv")
        db.watchHistoryDao().insert(histRow)

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/Movies/a.mkv", "/Movies/b.mkv", isDir = false)

        val newFav = db.favoriteDao().findByKey(1L, cipher.hmac("/Movies/b.mkv"))!!
        assertEquals("存储键改为 HMAC(新路径)", cipher.hmac("/Movies/b.mkv"), newFav.path)
        assertEquals("pathCipher 重加密后可解出新路径", "/Movies/b.mkv", NvFavoriteCipherRows.plainPath(cipher, newFav))
        assertEquals("title 密文原样保留", favRow.title, newFav.title)
        assertNull("旧 hash 键行已不在", db.favoriteDao().findByKey(1L, cipher.hmac("/Movies/a.mkv")))
        val newHist = db.watchHistoryDao().findByKey(1L, cipher.hmac("/Movies/b.mkv"))!!
        assertEquals("/Movies/b.mkv", NvHistoryCipherRows.plainPath(cipher, newHist))
        assertEquals(histRow.title, newHist.title)
    }

    @Test
    fun `密文行解不开_hash键确证归属_failClosed删除`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        // 前缀合法但密文损坏（生产 Keystore 换机/损坏同形）：path=HMAC(目标路径) 可精确确证归属
        db.favoriteDao().insert(
            favorite(1L, cipher.hmac("/x/a.mkv")).copy(pathCipher = "nvpenc1:AAAA:BBBB"),
        )
        db.watchHistoryDao().insert(
            history(1L, cipher.hmac("/x/a.mkv")).copy(pathCipher = "nvpenc1:AAAA:BBBB"),
        )

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/x/a.mkv", "/x/b.mkv", isDir = false)

        assertTrue(db.favoriteDao().allForKey(1L).isEmpty())
        assertTrue(db.watchHistoryDao().allForKey(1L).isEmpty())
    }

    @Test
    fun `密文行解不开_目录枚举无法判定归属_保守不动`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        // 解不开且 hash 键不等于被改目录（可能属于任意无关路径）——无法判定归属即不动
        val brokenPath = cipher.hmac("/unrelated/z.mkv")
        db.favoriteDao().insert(favorite(1L, brokenPath).copy(pathCipher = "nvpenc1:AAAA:BBBB"))
        val brokenId = db.favoriteDao().findByKey(1L, brokenPath)!!.id

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/media", "/store", isDir = true)

        val after = db.favoriteDao().allForKey(1L).single()
        assertEquals("归属不可证的 BROKEN 行不越权删除（保守口径）", brokenId, after.id)
        assertEquals("nvpenc1:AAAA:BBBB", after.pathCipher)
    }

    // ---- 4. UNIQUE 碰撞：删目标行再改写、账本单行、事务不炸 ----

    @Test
    fun `unique碰撞_删目标行再改写_三表账本单行_事务不炸`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        db.favoriteDao().insert(favorite(1L, "/old/a.mkv", title = "oldFav"))
        db.favoriteDao().insert(favorite(1L, "/new/a.mkv", title = "targetFav"))
        db.watchHistoryDao().insert(history(1L, "/old/a.mkv", positionMs = 5_000L))
        db.watchHistoryDao().insert(history(1L, "/new/a.mkv", positionMs = 9_000L))
        val miOld = mediaItem(1L, "/old/a.mkv")
        val miTarget = mediaItem(1L, "/new/a.mkv")
        db.mediaItemDao().upsertAll(listOf(miOld, miTarget))
        val savedOld = db.mediaItemDao().findByKey(1L, "/old/a.mkv")!!
        val savedTarget = db.mediaItemDao().findByKey(1L, "/new/a.mkv")!!
        assertTrue(savedOld.id != savedTarget.id)

        NvLedgerOps.migrateKeysForRename(db, cipher, source, "/old", "/new", isDir = true)

        // favorites：旧行存活（title=oldFav 证迁移的是旧行）、目标行被删、账本单行
        val favs = db.favoriteDao().allForKey(1L)
        assertEquals(1, favs.size)
        assertEquals("oldFav", favs.single().title)
        assertEquals("/new/a.mkv", favs.single().path)
        // history：同策略
        val hists = db.watchHistoryDao().allForKey(1L)
        assertEquals(1, hists.size)
        assertEquals(5_000L, hists.single().positionMs)
        // media_items：旧行 id 存活、目标行被删
        assertEquals(listOf("/new/a.mkv"), db.mediaItemDao().allPaths(1L))
        assertEquals(savedOld.id, db.mediaItemDao().findByKey(1L, "/new/a.mkv")!!.id)
    }

    // ---- 5. wipe 后 Flow 发射（InvalidationTracker 实证） ----

    @Test
    fun `purge删除后_observeAll有发射_invalidationTracker实证`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        db.favoriteDao().insert(favorite(1L, "/x/a.mkv"))
        val emissions = mutableListOf<List<FavoriteEntity>>()
        val job = launch { db.favoriteDao().observeAll().collect { emissions.add(it) } }
        withTimeout(10_000) { while (emissions.isEmpty()) delay(20) }
        assertEquals(1, emissions.first().size)

        NvLedgerOps.purgeKeysForDelete(db, cipher, source, "/x/a.mkv", isDir = false)

        // DAO 删除必须触发 InvalidationTracker 广播（wipe block 内禁 raw execSQL 的红线实证：
        // execSQL 删行不广播、消费方会 stale 到重启——v1.0.0.9 已知地雷）
        withTimeout(10_000) { while (emissions.lastOrNull()?.isEmpty() != true) delay(20) }
        assertTrue("wipe 内 DAO 删除须有 Flow 发射", emissions.size >= 2)
        job.cancel()
    }

    // ---- 6. purge 全量：四表清理 + 缩略图文件删 + 规则清理 + sources 列回写 ----

    @Test
    fun `purge目录删除_四表清理_缩略图文件删_规则与sources列回写`() = runBlocking {
        val thumb = tmp.newFile("thumb1.jpg")
        val source = sourceEntity(SourceType.WEBDAV, 1L).copy(
            scanRoots = ScanRoots.encode(listOf("/media", "/photos")),
            excludedDirs = ScanRoots.encode(listOf("/media/tmp")),
        )
        val sid = db.sourceDao().insert(source)
        db.favoriteDao().insert(favorite(1L, "/media/a.mkv"))
        db.favoriteDao().insert(cipherFavorite(1L, "/media/locked.mkv"))
        db.watchHistoryDao().insert(history(1L, "/media/a.mkv"))
        db.watchHistoryDao().insert(history(1L, "/other/c.mkv"))
        db.mediaItemDao().upsertAll(listOf(
            mediaItem(1L, "/media/a.mkv", thumbnailPath = thumb.absolutePath),
            mediaItem(1L, "/media/sub/b.mkv"),
            mediaItem(1L, "/other/c.mkv"),
        ))
        val ruleDao = db.privacyRuleDao()
        ruleDao.upsert(rule(1L, "/media"))
        ruleDao.upsert(rule(1L, "/media/sub", lockEnabled = false))
        ruleDao.upsert(rule(1L, "/other"))

        assertTrue(thumb.isFile)
        // 调用契约：sources 两列回写前按 getById 重读库内行（T3-P2-2，stale 传参行不整行回写）
        NvLedgerOps.purgeKeysForDelete(db, cipher, source, "/media", isDir = true)

        // favorites：明文 + 密文（解密前缀匹配）全清
        assertTrue(db.favoriteDao().allForKey(1L).isEmpty())
        // history：目录内清、目录外留
        assertNull(db.watchHistoryDao().findByKey(1L, "/media/a.mkv"))
        assertNotNull2(db.watchHistoryDao().findByKey(1L, "/other/c.mkv"))
        // media_items：行清 + thumbnailPath 落盘文件删
        assertEquals(listOf("/other/c.mkv"), db.mediaItemDao().allPaths(1L))
        assertFalse("缩略图文件必须被删", thumb.isFile)
        // privacy_rules：精确 + 嵌套全清、目录外留
        val dirs = ruleDao.all().mapNotNull { cipher.decrypt(it.dirCipher) }.sorted()
        assertEquals(listOf("/other"), dirs)
        // sources 两列：scanRoots 命中项移除、excludedDirs 全删 → null（T1 契约）
        val saved = db.sourceDao().getById(sid)!!
        assertEquals(listOf("/photos"), ScanRoots.parse(saved.scanRoots))
        assertNull(saved.excludedDirs)
    }

    // ---- 7. sources.scanRoots / excludedDirs 回写（rename / 全删→null / DISABLED 透传） ----

    @Test
    fun `scanRoots_excludedDirs回写_rename改写_全删null_disable透传`() = runBlocking {
        // rename：两列前缀改写（含 excludedDirs 子项跟随）；传当前库内行（整行回写契约）
        val s1Entity = sourceEntity(SourceType.WEBDAV, 1L).copy(
            scanRoots = ScanRoots.encode(listOf("/media", "/photos")),
            excludedDirs = ScanRoots.encode(listOf("/media/tmp")),
        )
        val s1 = db.sourceDao().insert(s1Entity)
        NvLedgerOps.migrateKeysForRename(db, cipher, s1Entity, "/media", "/store", isDir = true)
        val saved1 = db.sourceDao().getById(s1)!!
        assertEquals(listOf("/store", "/photos"), ScanRoots.parse(saved1.scanRoots))
        assertEquals(listOf("/store/tmp"), ScanRoots.parse(saved1.excludedDirs))

        // delete 全删 → scanRoots 列写 null（回退扫根；绝不以 DISABLED 兜底）
        val s2Entity = sourceEntity(SourceType.WEBDAV, 2L).copy(scanRoots = ScanRoots.encode(listOf("/media")))
        val s2 = db.sourceDao().insert(s2Entity)
        NvLedgerOps.purgeKeysForDelete(db, cipher, s2Entity, "/media", isDir = true)
        assertNull("命中项全部删除后列写 null（T1 rewritePathsInJson 契约）", db.sourceDao().getById(s2)!!.scanRoots)

        // DISABLED 字面哨兵透传：「仅作文件源」不受目录改名扰动
        val s3Entity = sourceEntity(SourceType.WEBDAV, 3L).copy(
            scanRoots = ScanRoots.DISABLED,
            excludedDirs = ScanRoots.encode(listOf("/media/tmp")),
        )
        val s3 = db.sourceDao().insert(s3Entity)
        NvLedgerOps.migrateKeysForRename(db, cipher, s3Entity, "/media", "/store", isDir = true)
        val saved3 = db.sourceDao().getById(s3)!!
        assertEquals(ScanRoots.DISABLED, saved3.scanRoots)
        assertEquals(listOf("/store/tmp"), ScanRoots.parse(saved3.excludedDirs))
    }

    // ---- 8. 软解路由键：NAS encode 形态 + LOCAL 形态迁移、delete 删键 ----

    @Test
    fun `softroute键_NAS_encode形态_目录枚举迁移与文件键对迁移`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        putSoft(playerStore, novaxBody(1L, "/Movies/a.mkv"), "dolby_vision")
        putSoft(playerStore, novaxBody(1L, "/Movies/sub/b.mkv"), "video_track")
        putSoft(playerStore, novaxBody(1L, "/Other/c.mkv"), "audio_track")
        putSoft(playerStore, novaxBody(9L, "/Movies/d.mkv"), "audio_track")   // 他源键

        NvLedgerOps.migratePathKeysForRename(source, "/Movies", "/Films", isDir = true, playerStore, uiStore)

        // 目录自身与嵌套子级键迁移、值原样
        assertEquals("dolby_vision", softValue(playerStore, novaxBody(1L, "/Films/a.mkv")))
        assertEquals("video_track", softValue(playerStore, novaxBody(1L, "/Films/sub/b.mkv")))
        assertNull(softValue(playerStore, novaxBody(1L, "/Movies/a.mkv")))
        assertNull(softValue(playerStore, novaxBody(1L, "/Movies/sub/b.mkv")))
        // 目录外与他源键不牵连
        assertEquals("audio_track", softValue(playerStore, novaxBody(1L, "/Other/c.mkv")))
        assertEquals("audio_track", softValue(playerStore, novaxBody(9L, "/Movies/d.mkv")))

        // 文件：planSoftRouteKeyRename 键对严格重建
        putSoft(playerStore, novaxBody(1L, "/x/a.mkv"), "video_track")
        NvLedgerOps.migratePathKeysForRename(source, "/x/a.mkv", "/x/b.mkv", isDir = false, playerStore, uiStore)
        assertEquals("video_track", softValue(playerStore, novaxBody(1L, "/x/b.mkv")))
        assertNull(softValue(playerStore, novaxBody(1L, "/x/a.mkv")))
    }

    @Test
    fun `softroute键_LOCAL绝对路径形态迁移_delete删键_外部URL不牵连`() = runBlocking {
        val root = "/storage/emulated/0/Movies"
        val source = sourceEntity(SourceType.LOCAL, 2L, shareOrPath = root)
        putSoft(playerStore, absOf(root, "/a.mkv"), "video_track")
        putSoft(playerStore, absOf(root, "/sub/b.mkv"), "dolby_vision")
        putSoft(playerStore, "/storage/emulated/0/Photos/p.jpg", "video_track")
        putSoft(playerStore, "https://example.com/v.mp4", "video_track")   // 外部 URL 键形态

        NvLedgerOps.migratePathKeysForRename(source, "/a.mkv", "/b.mkv", isDir = false, playerStore, uiStore)
        assertEquals("video_track", softValue(playerStore, absOf(root, "/b.mkv")))
        assertNull(softValue(playerStore, absOf(root, "/a.mkv")))
        assertEquals("video_track", softValue(playerStore, "/storage/emulated/0/Photos/p.jpg"))
        assertEquals("video_track", softValue(playerStore, "https://example.com/v.mp4"))

        // delete 文件：精确键删
        NvLedgerOps.purgePathKeysForDelete(source, "/b.mkv", isDir = false, playerPrefs = playerStore)
        assertNull(softValue(playerStore, absOf(root, "/b.mkv")))

        // delete 目录：前缀枚举删（NAS/LOCAL 两形态在 LOCAL 源下只涉及 abs 形态），无关键留
        NvLedgerOps.purgePathKeysForDelete(source, "/sub", isDir = true, playerPrefs = playerStore)
        assertNull(softValue(playerStore, absOf(root, "/sub/b.mkv")))
        assertEquals("video_track", softValue(playerStore, "/storage/emulated/0/Photos/p.jpg"))

        // NAS 源 delete 文件：novax 形态键删、LOCAL abs 形态键与他源不牵连
        val nas = sourceEntity(SourceType.WEBDAV, 1L)
        putSoft(playerStore, novaxBody(1L, "/x/a.mkv"), "audio_track")
        putSoft(playerStore, novaxBody(9L, "/x/a.mkv"), "audio_track")
        NvLedgerOps.purgePathKeysForDelete(nas, "/x/a.mkv", isDir = false, playerPrefs = playerStore)
        assertNull(softValue(playerStore, novaxBody(1L, "/x/a.mkv")))
        assertEquals("audio_track", softValue(playerStore, novaxBody(9L, "/x/a.mkv")))
    }

    // ---- 9. files_last_dir：目录前缀改写、文件与 delete 不动 ----

    @Test
    fun `files_last_dir_目录前缀改写_文件与delete不动`() = runBlocking {
        val source = sourceEntity(SourceType.WEBDAV, 1L)
        uiStore.edit { it[stringPreferencesKey(NvLedgerOps.filesLastDirKey(1L))] = "/Movies/sub" }

        NvLedgerOps.migratePathKeysForRename(source, "/Movies", "/Films", isDir = true, playerStore, uiStore)
        assertEquals("目录改名后上次浏览目录跟随", "/Films/sub", uiLastDir(1L))

        // 文件改名不动（last_dir 是目录语义）
        NvLedgerOps.migratePathKeysForRename(source, "/Films/sub/c.mkv", "/Films/sub/d.mkv", isDir = false, playerStore, uiStore)
        assertEquals("/Films/sub", uiLastDir(1L))

        // delete 不动（自愈回落根目录，设计 §5.2-4-4）
        NvLedgerOps.purgePathKeysForDelete(source, "/Films/sub", isDir = true, playerPrefs = playerStore)
        assertEquals("delete 不清 files_last_dir（自愈回落）", "/Films/sub", uiLastDir(1L))

        // 根记录 ""（回落根目录）不受牵连
        uiStore.edit { it[stringPreferencesKey(NvLedgerOps.filesLastDirKey(1L))] = "" }
        NvLedgerOps.migratePathKeysForRename(source, "/Films", "/Show", isDir = true, playerStore, uiStore)
        assertEquals("", uiLastDir(1L))
    }

    // ---- 10. privacy_rules 迁移/清理回归（既有口径收口后逐行保持） ----

    @Test
    fun `privacy_rules_目录改名迁移与删除清理回归`() = runBlocking {
        val ruleDao = db.privacyRuleDao()
        ruleDao.upsert(rule(1L, "/Movies"))
        ruleDao.upsert(rule(1L, "/Movies/sub", lockEnabled = false))
        ruleDao.upsert(rule(1L, "/Other"))
        val brokenId = ruleDao.upsert(
            PrivacyRuleEntity(
                sourceId = 1L, keyHash = "deadbeef", dirCipher = "nvpenc1:AAAA:BBBB",
                displayCipher = "", createdAt = 1L,
            ),
        )

        NvLedgerOps.migrateKeysForRename(db, cipher, sourceEntity(SourceType.WEBDAV, 1L), "/Movies", "/Films", isDir = true)

        val rules = ruleDao.all().mapNotNull { r -> cipher.decrypt(r.dirCipher)?.let { it to r } }.toMap()
        // 精确命中：前缀 + keyHash + 展示名同步
        val self = rules.getValue("/Films")
        assertEquals(cipher.hmac("/Films"), self.keyHash)
        assertEquals("Films", cipher.decrypt(self.displayCipher))
        // 嵌套子级：前缀跟随、displayCipher 原样
        val child = rules.getValue("/Films/sub")
        assertEquals(cipher.hmac("/Films/sub"), child.keyHash)
        assertEquals("sub", cipher.decrypt(child.displayCipher))
        // 目录外与 BROKEN 原样（解不开不动 fail-closed）
        assertNotNull2(rules["/Other"])
        val broken = ruleDao.all().single { it.id == brokenId }
        assertEquals("nvpenc1:AAAA:BBBB", broken.dirCipher)
        assertEquals("deadbeef", broken.keyHash)

        // delete：目录内规则清、目录外与 BROKEN 留（fail-closed）
        NvLedgerOps.purgeKeysForDelete(db, cipher, sourceEntity(SourceType.WEBDAV, 1L), "/Films", isDir = true)
        val after = ruleDao.all().mapNotNull { r -> cipher.decrypt(r.dirCipher)?.let { it to r } }.toMap()
        assertNull(after["/Films"])
        assertNull(after["/Films/sub"])
        assertNotNull2(after["/Other"])
        assertEquals("BROKEN 规则解不开不动（fail-closed）", 2, ruleDao.all().size)
    }

    // ---- 11. 在播键判定（纯函数） ----

    @Test
    fun `isCurrentlyPlaying_精确键命中与排除`() {
        val nas: Pair<Long?, String> = 5L to "/Movies/a.mkv"
        assertTrue(NvLedgerOps.isCurrentlyPlaying(nas, 5L, "/Movies/a.mkv"))
        assertFalse("源不同不命中", NvLedgerOps.isCurrentlyPlaying(nas, 6L, "/Movies/a.mkv"))
        assertFalse("路径不同不命中", NvLedgerOps.isCurrentlyPlaying(nas, 5L, "/Movies/b.mkv"))
        assertFalse("无在播恒 false（默认实现退化为不拦截）", NvLedgerOps.isCurrentlyPlaying(null, 5L, "/Movies/a.mkv"))
        assertFalse("目录前缀不算在播条目（包含判定归调用方）", NvLedgerOps.isCurrentlyPlaying(nas, 5L, "/Movies"))
        val local: Pair<Long?, String> = null to "/storage/emulated/0/Movies/a.mkv"
        assertTrue(NvLedgerOps.isCurrentlyPlaying(local, null, "/storage//emulated/0/Movies/a.mkv"))
        assertFalse(NvLedgerOps.isCurrentlyPlaying(local, 5L, "/storage/emulated/0/Movies/a.mkv"))
    }

    // ---- 12. backfillSize 封装（VM 不算 HMAC；密文行走 hash 键） ----

    @Test
    fun `backfillSize_明文与密文行回填_sizeNull不写`() = runBlocking {
        seamOriginal = NvFavoriteCipherTestSeam.swapWith(cipher)
        try {
            db.favoriteDao().insert(favorite(1L, "/x/a.mkv"))
            db.favoriteDao().insert(cipherFavorite(1L, "/x/lock.mkv"))

            NvFavoriteDirect.backfillSize(db, 1L, "/x/a.mkv", 123L)
            assertEquals(123L, db.favoriteDao().findByKey(1L, "/x/a.mkv")!!.sizeBytes)
            // VM 只给明文 path——封装内部算 HMAC 命中密文行（hash 键）
            NvFavoriteDirect.backfillSize(db, 1L, "/x/lock.mkv", 456L)
            assertEquals(456L, db.favoriteDao().findByKey(1L, cipher.hmac("/x/lock.mkv"))!!.sizeBytes)
            // null 不写（防把已知大小清掉）
            NvFavoriteDirect.backfillSize(db, 1L, "/x/a.mkv", null)
            assertEquals(123L, db.favoriteDao().findByKey(1L, "/x/a.mkv")!!.sizeBytes)
            // 未命中零行更新不抛错
            NvFavoriteDirect.backfillSize(db, 1L, "/x/ghost.mkv", 7L)
            assertTrue(db.favoriteDao().allForKey(1L).size == 2)
        } finally {
            seamOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
            seamOriginal = null
        }
    }

    // ---- 13. 键推导与同构互锚（internal 纯函数） ----

    @Test
    fun `renameKeysOf_三套键推导_NAS与LOCAL`() {
        val nas = NvLedgerOps.renameKeysOf(sourceEntity(SourceType.WEBDAV, 5L), "/Movies", "/Films")
        assertEquals(5L, nas.ledgerSid)
        assertEquals("/Movies", nas.ledgerFrom)
        assertEquals("/Movies", nas.relFrom)
        assertEquals("/Films", nas.ledgerTo)

        val local = NvLedgerOps.renameKeysOf(sourceEntity(SourceType.LOCAL, 5L, "/storage/emulated/0/Movies"), "/a.mkv", "/b.mkv")
        assertNull("LOCAL 行账本键 sid=null（mediaKeyOf 口径）", local.ledgerSid)
        assertEquals("/storage/emulated/0/Movies/a.mkv", local.ledgerFrom)
        assertEquals("/a.mkv", local.relFrom)
    }

    // ---- 14.（T4 销项）P2-2：sources 两列回写按 getById 重读，stale 传参行不整行回写 ----

    @Test
    fun `sources列回写_getById重读_stale传参行不整行回写`() = runBlocking {
        val sEntity = sourceEntity(SourceType.WEBDAV, 1L).copy(
            scanRoots = ScanRoots.encode(listOf("/a", "/b")),
            excludedDirs = ScanRoots.encode(listOf("/b/tmp")),
        )
        val sid = db.sourceDao().insert(sEntity)
        // 传参行落库后被另一链路改写（如向导改昵称+补扫根）——传参行即 stale
        db.sourceDao().update(sEntity.copy(nickname = "renamed", scanRoots = ScanRoots.encode(listOf("/a", "/b", "/c"))))
        val stale = sEntity.copy(scanRoots = ScanRoots.encode(listOf("/a", "/b")))

        NvLedgerOps.purgeKeysForDelete(db, cipher, stale, "/b", isDir = true)

        val saved = db.sourceDao().getById(sid)!!
        assertEquals("库内新增的 /c 扫根必须存活（stale 整行回写会丢它）", listOf("/a", "/c"), ScanRoots.parse(saved.scanRoots))
        assertEquals("excludedDirs 唯一项被删 → 列写 null（T1 契约）", emptyList<String>(), ScanRoots.parse(saved.excludedDirs))
        assertEquals("库内行的其他列（昵称）保持最新值", "renamed", saved.nickname)

        // rename 场景同口径：stale 传参行不覆盖库内新扫根
        NvLedgerOps.migrateKeysForRename(db, cipher, stale, "/c", "/store", isDir = true)
        assertEquals(listOf("/a", "/store"), ScanRoots.parse(db.sourceDao().getById(sid)!!.scanRoots))
    }

    // ---- 15.（T4 销项）P2-5：解密好 / encrypt 返 null → 重加密失败按删分支 ----

    @Test
    fun `密文行解密好但加密返null_重加密失败按删分支`() = runBlocking {
        val brokenEncrypt = object : NvPrivacyCipher {
            override fun encrypt(plain: String): String? = null   // Keystore 不可用形态
            override fun decrypt(cipherText: String): String? = cipher.decrypt(cipherText)
            override fun hmac(plain: String): String = cipher.hmac(plain)   // 同密钥：hash 键可确证归属
        }
        db.favoriteDao().insert(cipherFavorite(1L, "/x/a.mkv"))
        db.watchHistoryDao().insert(cipherHistory(1L, "/x/a.mkv"))

        NvLedgerOps.migrateKeysForRename(db, brokenEncrypt, sourceEntity(SourceType.WEBDAV, 1L), "/x/a.mkv", "/x/b.mkv", isDir = false)

        assertTrue("favorites 重加密失败行删除（不可迁移的密文行留旧键即幽灵行）", db.favoriteDao().allForKey(1L).isEmpty())
        assertTrue("history 重加密失败行删除", db.watchHistoryDao().allForKey(1L).isEmpty())
    }

    // ---- 16.（T4 接线）在播禁写判定：精确 + 目录子级（T3-P2-6） ----

    @Test
    fun `isWriteTargetPlaying_精确与目录子级判定`() {
        val playing: Pair<Long?, String> = 5L to "/Movies/a.mkv"
        assertTrue("文件写目标=在播条目（精确）", NvLedgerOps.isWriteTargetPlaying(playing, 5L, "/Movies/a.mkv", isDir = false))
        assertTrue("目录写目标含在播子级（前缀覆盖）", NvLedgerOps.isWriteTargetPlaying(playing, 5L, "/Movies", isDir = true))
        assertTrue("目录条目路径带尾斜杠形态同判定", NvLedgerOps.isWriteTargetPlaying(playing, 5L, "/Movies/", isDir = true))
        assertTrue("目录自身在播（精确）", NvLedgerOps.isWriteTargetPlaying(5L to "/Movies", 5L, "/Movies/", isDir = true))
        assertFalse("无关目录不拦", NvLedgerOps.isWriteTargetPlaying(playing, 5L, "/Other", isDir = true))
        assertFalse("他源不拦", NvLedgerOps.isWriteTargetPlaying(playing, 6L, "/Movies", isDir = true))
        assertFalse("无在播恒不拦", NvLedgerOps.isWriteTargetPlaying(null, 5L, "/Movies", isDir = true))
        assertFalse("文件目标不叠子级判定（文件无子级）", NvLedgerOps.isWriteTargetPlaying(playing, 5L, "/Movies", isDir = false))
        val local: Pair<Long?, String> = null to "/storage/emulated/0/Movies/a.mkv"
        assertTrue("LOCAL 目录子级", NvLedgerOps.isWriteTargetPlaying(local, null, "/storage/emulated/0/Movies", isDir = true))
        assertFalse("LOCAL 无关目录", NvLedgerOps.isWriteTargetPlaying(local, null, "/storage/emulated/0/Photos", isDir = true))
    }

    // ---- 17.（T4 接线）在播键反解（PlaybackService spec → 账本键，playUrl 逆形） ----

    @Test
    fun `playingKeyOfSpecUrl_NAS与LOCAL反解与边界`() {
        val nas = sourceEntity(SourceType.WEBDAV, 5L)
        val novaxUrl = "novax://5" + Uri.encode(NvPaths.normalize("/Movies/a b.mkv"), "/")
        val key = NvLedgerOps.playingKeyOfSpecUrl(novaxUrl, nas)!!
        assertEquals(5L, key.first)
        assertEquals("novax 剥前缀 + decode 还原（空格）", "/Movies/a b.mkv", key.second)
        // 中文路径 round trip
        val cnUrl = "novax://5" + Uri.encode(NvPaths.normalize("/剧集/x.mkv"), "/")
        assertEquals("/剧集/x.mkv", NvLedgerOps.playingKeyOfSpecUrl(cnUrl, nas)!!.second)
        // LOCAL：videoUrl 即绝对路径原串
        val local = sourceEntity(SourceType.LOCAL, 2L, shareOrPath = "/storage/emulated/0/Movies")
        val absUrl = NvLedgerOps.localAbsOf("/storage/emulated/0/Movies", "/a.mkv")
        val localKey = NvLedgerOps.playingKeyOfSpecUrl(absUrl, local)!!
        assertNull("LOCAL 账本键 sid=null", localKey.first)
        assertEquals(absUrl, localKey.second)
        // 边界：源 id 不咬前缀（"novax://5" 不吃 "novax://55/x"）
        assertNull(NvLedgerOps.playingKeyOfSpecUrl("novax://55/x.mkv", nas))
        // 边界：非路径后缀不猜（"novax://5external"）
        assertNull(NvLedgerOps.playingKeyOfSpecUrl("novax://5external", nas))
        // 边界：外部 URL / 其他 scheme 与 null 源
        assertNull(NvLedgerOps.playingKeyOfSpecUrl("https://example.com/v.mp4", nas))
        assertNull(NvLedgerOps.playingKeyOfSpecUrl(novaxUrl, null))
    }

    /**
     * T4 复审 P1-1 锚：生产 LOCAL 播放的实际形态是 `novaxSource=null` + 裸绝对路径
     * （PlayerActivity 非 novax 分支）——该形态必须反解出本地账本键 (null, abs)，
     * 否则 LOCAL 在播禁写整体失效。显式 LOCAL 实体替身不得再作为唯一覆盖。
     */
    @Test
    fun `playingKeyOfSpecUrl_source为null的绝对路径_反解LOCAL账本键`() {
        val abs = "/storage/emulated/0/Movies/a.mkv"
        val key = NvLedgerOps.playingKeyOfSpecUrl(abs, null)!!
        assertNull("LOCAL 账本键 sid=null", key.first)
        assertEquals(abs, key.second)
        // null 源的非路径串仍不猜（外部 URL 不冒充本地路径）
        assertNull(NvLedgerOps.playingKeyOfSpecUrl("https://example.com/v.mp4", null))
        assertNull(NvLedgerOps.playingKeyOfSpecUrl("novax://5/x", null))
    }

    @Test
    fun `localAbsOf与_NvPlaybackLauncher_localPath_互锚`() {
        for (root in listOf("/storage/emulated/0/Movies/", "/storage/emulated/0/Movies", "E:\\Movies")) {
            for (rel in listOf("/sub/a.mkv", "sub/a.mkv")) {
                assertEquals(
                    NvPlaybackLauncher.localPath(root, rel),
                    NvLedgerOps.localAbsOf(root, NvPaths.normalize(rel)),
                )
            }
        }
    }

    private fun assertNotNull2(actual: Any?) = assertTrue("expected non-null", actual != null)
}
