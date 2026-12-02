package com.novax.app.ui.favorites

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvFavoriteCipherRows
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import com.novax.app.ui.home.favoriteKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 收藏页 VM 用例（收藏页与NAS文件管理 T7，真 Room 实库 + 真 VM）：
 *
 * - 隐私过滤：密文行注入 cipher 解密明文展示；密钥损坏（decrypt 恒 null）fail-closed 滤除、
 *   明文行不受影响（锁定行滤除的判定语义由 NvPrivacyListFilterTest 钉死，本用例钉 VM 接线）；
 * - 排序/搜索页内态：默认收藏时间降序 + 文件夹恒置顶；切换名称升序；查询过滤；
 * - 3 级 stat 兜底：成功双口径回填（明文键 + hash 键，含密文行）；失败/-1 哨兵静默留 null +
 *   会话 memo（重放不重复 stat）；文件夹/LOCAL/无源行零 stat；
 * - 长按取消收藏：明文行与密文行（hash 键）双口径删除。
 *
 * 环境变通（与 FilesFavoriteWriteRobolectricTest 同款）：Robolectric 无 AndroidKeyStore →
 * ①NvFavoriteDirect.CIPHER 经测试缝换固定密钥软算法（取消收藏走 NvFavoriteDirect 需要 hmac）；
 * ②VM 展示密文经构造参数注入同一软算法；③保持生产同构 Dispatchers.Main（Robolectric 暂停
 * 主 Looper），轮询间 idle() 泵主线程。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FavoritesViewModelRobolectricTest {

    private var cipherOriginal: NvPrivacyCipher? = null

    /** 固定密钥软算法（HmacSHA256 + AES/GCM 加解密全通），替代 Robolectric 上不可用的 AndroidKeyStore */
    private fun fakeCipher(decryptFail: Boolean = false): NvPrivacyCipher {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val macKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256")
        return object : NvPrivacyCipher {
            override fun encrypt(plain: String): String? = runCatching {
                val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
                NvPrivacyCrypto.CIPHER_PREFIX + java.util.Base64.getEncoder().encodeToString(c.iv) + ":" +
                    java.util.Base64.getEncoder().encodeToString(c.doFinal(plain.toByteArray()))
            }.getOrNull()
            override fun decrypt(cipherText: String): String? = runCatching {
                if (decryptFail) return null
                require(cipherText.startsWith(NvPrivacyCrypto.CIPHER_PREFIX))
                val p = cipherText.removePrefix(NvPrivacyCrypto.CIPHER_PREFIX).split(":")
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, java.util.Base64.getDecoder().decode(p[0])))
                String(c.doFinal(java.util.Base64.getDecoder().decode(p[1])))
            }.getOrNull()
            override fun hmac(plain: String): String =
                Mac.getInstance("HmacSHA256").run { init(macKey); doFinal(plain.toByteArray()) }
                    .joinToString("") { "%02x".format(it) }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        com.novax.app.NvRobolectricSingletonReset.resetDbAndPrivacy()
        cipherOriginal = NvFavoriteCipherTestSeam.swapWith(fakeCipher())
        // VM 管线（stateIn 共享 + init stat 收集器）挂在 Dispatchers.Main——换测试调度器
        // 即时执行，绕开 Robolectric 暂停主 Looper 的泵送不可靠面（UpdateViewModelStateMachineTest
        // 仓内先例）；本 VM 零 Toast 路径，Unconfined 恢复线无影响
        Dispatchers.setMain(kotlinx.coroutines.test.UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        cipherOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
        com.novax.app.NvRobolectricSingletonReset.resetDbAndPrivacy()
    }

    /** 订阅 state（启动 WhileSubscribed 共享）后轮询至条件满足（防死等；Room 异步落库用轮询兜） */
    private suspend fun awaitState(
        vm: FavoritesViewModel,
        cond: (FavoritesUiState) -> Boolean,
    ): FavoritesUiState {
        val sub = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch { vm.state.collect { } }
        try {
            return withTimeout(10_000) {
                var s = vm.state.value
                while (!cond(s)) {
                    delay(20)
                    s = vm.state.value
                }
                s
            }
        } finally {
            sub.cancel()
        }
    }

    private suspend fun awaitCond(cond: suspend () -> Boolean) {
        withTimeout(10_000) {
            while (!cond()) {
                delay(20)
            }
        }
    }

    private fun craftCipherRow(
        cipher: NvPrivacyCipher,
        sourceId: Long?,
        plainPath: String,
        title: String,
        kind: String,
        addedAt: Long,
        sizeBytes: Long? = null,
    ): FavoriteEntity = NvFavoriteCipherRows.cipherRow(
        cipher,
        FavoriteEntity(
            sourceId = sourceId, path = plainPath, title = title, kind = kind,
            addedAt = addedAt, sizeBytes = sizeBytes,
        ),
    )!!

    // ---------- 隐私过滤 + 排序/搜索 ----------

    @Test
    fun state_plainRows_sortedFolderFirst_addedDesc_searchAndSortModes() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/beta.mkv", title = "beta", kind = "MOVIE", addedAt = 2L))
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/合集", title = "合集", kind = FavoriteEntity.KIND_FOLDER, addedAt = 1L))
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/Alpha.mkv", title = "Alpha", kind = "MOVIE", addedAt = 3L))
        val vm = FavoritesViewModel(app, displayCipher = fakeCipher(), statSizeOf = { _, _ -> 42L })
        try {
            val s = awaitState(vm) { it.total == 3 }
            // 默认 ADDED_DESC + 文件夹恒置顶
            assertEquals(listOf("合集", "Alpha", "beta"), s.rows.map { it.title })
            assertTrue(s.rows[0].isFolder)
            assertEquals(listOf("MOVIE"), s.rows.drop(1).map { it.kind }.distinct())
            // 名称升序：文件夹仍置顶
            vm.setSortMode(NvFavoriteSortMode.NAME_ASC)
            val s2 = awaitState(vm) { it.sortMode == NvFavoriteSortMode.NAME_ASC }
            assertEquals(listOf("合集", "Alpha", "beta"), s2.rows.map { it.title })   // lowercase 不敏感
            // 搜索过滤 + total 区分空态
            vm.onQueryChange("alp")
            val s3 = awaitState(vm) { it.query == "alp" }
            assertEquals(listOf("Alpha"), s3.rows.map { it.title })
            assertEquals(3, s3.total)
            vm.exitSearch()
            val s4 = awaitState(vm) { it.rows.size == 3 }
            assertEquals(3, s4.total)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun state_cipherRow_decryptedDisplay_keyUsesPlainPath() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        val fake = fakeCipher()
        dao.insert(craftCipherRow(fake, sourceId = 7L, plainPath = "/nas/私人/锁.mkv", title = "锁定的收藏", kind = "MOVIE", addedAt = 9L))
        dao.insert(FavoriteEntity(sourceId = 7L, path = "/nas/公开/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L))
        val vm = FavoritesViewModel(app, displayCipher = fake, statSizeOf = { _, _ -> 42L })
        try {
            val s = awaitState(vm) { it.total == 2 }
            val row = s.rows.firstOrNull { it.title == "锁定的收藏" }
            assertNotNull("密文行解密后明文展示", row)
            assertEquals("/nas/私人/锁.mkv", row!!.entity.path)
            assertEquals(favoriteKey(7L, "/nas/私人/锁.mkv"), row.key)   // 键用明文路径（展示形态）
            assertNull("展示形态不得残留 pathCipher", row.entity.pathCipher)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun state_cipherRow_failClosedFiltered_whenCipherBroken() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        val fake = fakeCipher()
        dao.insert(craftCipherRow(fake, sourceId = 7L, plainPath = "/nas/私人/锁.mkv", title = "锁定的收藏", kind = "MOVIE", addedAt = 9L))
        dao.insert(FavoriteEntity(sourceId = 7L, path = "/nas/公开/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L))
        // decrypt 恒 null（密钥丢失/损坏）→ 密文行滤除，明文行照常展示
        val vm = FavoritesViewModel(app, displayCipher = fakeCipher(decryptFail = true), statSizeOf = { _, _ -> 42L })
        try {
            val s = awaitState(vm) { it.total == 1 }
            assertEquals(listOf("a"), s.rows.map { it.title })
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    // ---------- 3 级 stat 兜底 ----------

    @Test
    fun statBackfill_success_dualKey_plainAndCipherRows() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = MediaDb.get(app)
        val dao = db.favoriteDao()
        db.sourceDao().insert(SourceEntity(id = 5L, type = SourceType.WEBDAV, nickname = "nas", shareOrPath = "/dav"))
        db.sourceDao().insert(SourceEntity(id = 6L, type = SourceType.SMB, nickname = "smb", shareOrPath = "media"))
        val fake = fakeCipher()
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L))
        dao.insert(craftCipherRow(fake, sourceId = 6L, plainPath = "/nas/私人/锁.mkv", title = "锁", kind = "MOVIE", addedAt = 2L))
        var statCalls = 0
        val vm = FavoritesViewModel(app, displayCipher = fake, statSizeOf = { _, _ -> statCalls++; 12345L })
        try {
            // 明文行按明文键命中；密文行（存储键=hash）由 backfillSizeIfAbsent 双口径命中
            awaitCond { dao.findByKey(5L, "/nas/a.mkv")?.sizeBytes == 12345L }
            awaitCond { dao.findByKey(6L, fake.hmac("/nas/私人/锁.mkv"))?.sizeBytes == 12345L }
            assertEquals(2, statCalls)
            // 密文行隐私列不受扰动（回填只改 sizeBytes）
            assertNotNull(dao.findByKey(6L, fake.hmac("/nas/私人/锁.mkv"))!!.pathCipher)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun statBackfill_folder_local_andMissingSource_neverStat() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = MediaDb.get(app)
        val dao = db.favoriteDao()
        db.sourceDao().insert(SourceEntity(id = 5L, type = SourceType.WEBDAV, nickname = "nas", shareOrPath = "/dav"))
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/合集", title = "合集", kind = FavoriteEntity.KIND_FOLDER, addedAt = 1L))
        dao.insert(FavoriteEntity(sourceId = null, path = "/sdcard/Movies/a.mkv", title = "a", kind = "MOVIE", addedAt = 2L))
        dao.insert(FavoriteEntity(sourceId = 99L, path = "/gone/a.mkv", title = "g", kind = "MOVIE", addedAt = 3L))   // 源已删
        var statCalls = 0
        val vm = FavoritesViewModel(app, displayCipher = fakeCipher(), statSizeOf = { _, _ -> statCalls++; 1L })
        try {
            awaitState(vm) { it.total == 3 }
            var settles = 0
            while (settles < 20) { delay(20); settles++ }
            assertEquals("文件夹/LOCAL/无源行零 stat", 0, statCalls)
            assertNull(dao.findByKey(5L, "/nas/合集")!!.sizeBytes)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun statBackfill_failureAndSentinel_silent_stayNull_memoPreventsRepeat() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = MediaDb.get(app)
        val dao = db.favoriteDao()
        db.sourceDao().insert(SourceEntity(id = 5L, type = SourceType.WEBDAV, nickname = "nas", shareOrPath = "/dav"))
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/offline.mkv", title = "o", kind = "MOVIE", addedAt = 1L))
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/nolen.mkv", title = "n", kind = "MOVIE", addedAt = 2L))
        var statCalls = 0
        val vm = FavoritesViewModel(
            app,
            displayCipher = fakeCipher(),
            statSizeOf = { _, path -> statCalls++; if (path.endsWith("offline.mkv")) throw java.io.IOException("down") else -1L },
        )
        try {
            awaitState(vm) { it.total == 2 }
            awaitCond { statCalls >= 2 }
            // 失败/-1 哨兵：静默留 null（不写库、不崩溃）
            awaitCond { statCalls == 2 }
            assertNull(dao.findByKey(5L, "/nas/offline.mkv")!!.sizeBytes)
            assertNull(dao.findByKey(5L, "/nas/nolen.mkv")!!.sizeBytes)
            // 触发一次重放（新增一行）：memo 生效，失败行不重复 stat
            dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/c.mkv", title = "c", kind = "MOVIE", addedAt = 3L, sizeBytes = 8L))
            awaitState(vm) { it.total == 3 }
            var settles = 0
            while (settles < 20) { delay(20); settles++ }
            assertEquals("会话 memo：重放不重复 stat", 2, statCalls)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    // ---------- 长按取消收藏（双口径删除） ----------

    @Test
    fun unfavorite_removesPlainRow_andCipherRowByPlainPath() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        val fake = fakeCipher()
        dao.insert(FavoriteEntity(sourceId = 5L, path = "/nas/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L))
        dao.insert(craftCipherRow(fake, sourceId = 5L, plainPath = "/nas/私人/锁.mkv", title = "锁", kind = "MOVIE", addedAt = 2L))
        val vm = FavoritesViewModel(app, displayCipher = fake, statSizeOf = { _, _ -> 42L })
        try {
            awaitState(vm) { it.total == 2 }
            vm.unfavorite(FavoriteEntity(sourceId = 5L, path = "/nas/a.mkv", title = "a", kind = "MOVIE", addedAt = 1L))
            vm.unfavorite(FavoriteEntity(sourceId = 5L, path = "/nas/私人/锁.mkv", title = "锁", kind = "MOVIE", addedAt = 2L))
            awaitState(vm) { it.total == 0 }
            assertNull(dao.findByKey(5L, "/nas/a.mkv"))
            assertNull(dao.findByKey(5L, fake.hmac("/nas/私人/锁.mkv")))   // hash 键行已删
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
