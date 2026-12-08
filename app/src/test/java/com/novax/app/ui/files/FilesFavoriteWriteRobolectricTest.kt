package com.novax.app.ui.files

import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.db.FavoriteDao
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.WatchKind
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 文件页收藏写点落库字段用例（收藏页与NAS文件管理 T6，真 Room 实库 + 真 VM 壳层）：
 *
 * - 长按收藏文件夹 → kind=FOLDER（WatchKind 字符串列扩展值）+ sizeBytes null；
 * - 长按收藏视频/音频 → kind 同现状（MOVIE/AUDIO）+ sizeBytes=列表行快照；
 * - 批量收藏文件+文件夹混选 → 文件夹同口径落库（设计 §5.4「长按与批量同口径」）、
 *   已在收藏中的跳过（键口径与 hash+plain 双口径零改动——本任务只多带字段落库）。
 *
 * 环境变通（两点，均测试侧、零生产改动）：
 * 1. Robolectric 无 AndroidKeyStore（仓内既有结论，FilesViewModelKeepExistingEndToEndTest kdoc），
 *    NvFavoriteDirect 双键查重的 hmac 必抛 → 反射换 [NvFavoriteDirect.CIPHER] 为固定密钥软算法
 *    实现（与 NvFavoriteDirectTest.fakeCipher 同构造），@AfterClass 还原；仅为本壳层用例解锁
 *    全链路，密文语义由 NvFavoriteDirectTest（JVM fake）覆盖。
 * 2. 不用 TestDispatcher.setMain（Unconfined 恢复会把 Toast 执行流带上 Room 事务线程 →
 *    「Can't toast on a thread that has not called Looper.prepare()」）：保持生产同构的
 *    Dispatchers.Main（Robolectric 暂停主 Looper），轮询间以 idle() 泵主线程消息
 *    （viewModelScope 恢复/Toast 均在主 Looper 线程执行，与真机同形）。
 *
 * 不插 sources 行：mediaKeyOf 对未知源恒走 (sourceId, path) 直连键回退（确定性映射），
 * 测试断言与键口径解耦。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FilesFavoriteWriteRobolectricTest {

    private var cipherOriginal: NvPrivacyCipher? = null

    /** 固定密钥软算法（HmacSHA256 + AES/GCM），替代 Robolectric 上不可用的 AndroidKeyStore */
    private fun fakeCipher(): NvPrivacyCipher {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val macKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256")
        return object : NvPrivacyCipher {
            override fun encrypt(plain: String): String? = runCatching {
                val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
                NvPrivacyCrypto.CIPHER_PREFIX + java.util.Base64.getEncoder().encodeToString(c.iv) + ":" +
                    java.util.Base64.getEncoder().encodeToString(c.doFinal(plain.toByteArray()))
            }.getOrNull()
            override fun decrypt(cipherText: String): String? = null   // 壳层用例不解密（无读链路）
            override fun hmac(plain: String): String =
                Mac.getInstance("HmacSHA256").run { init(macKey); doFinal(plain.toByteArray()) }
                    .joinToString("") { "%02x".format(it) }
        }
    }

    @Before
    fun setUp() {
        cipherOriginal = NvFavoriteCipherTestSeam.swapWith(fakeCipher())
    }

    @After
    fun tearDown() {
        // 用例里的 FilesViewModel 可能留下 viewModelScope 上发了不等结果的 DataStore 写入，收尾必须排空，
        // 否则本进程该 DataStore 之后写入全部不返回（根因见 NvRoboDataStoreDrain）
        try {
            org.junit.Assert.assertTrue(
                "DataStore 写入未在收尾时排空",
                com.novax.app.NvRoboDataStoreDrain.drain(ApplicationProvider.getApplicationContext()),
            )
        } finally {
            // 排空失败也要还原 cipher 测试缝，否则残留的 fake 会带进后面的用例类
            cipherOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
        }
    }

    /** 主 Looper 消息泵：viewModelScope 恢复段与 Toast 都排在暂停主 Looper 上，轮询间逐轮放行 */
    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** Room 真线程落库完成信号：泵主线程 + 轮询查行（withTimeout 防死等） */
    private suspend fun awaitRow(dao: FavoriteDao, sourceId: Long?, path: String): FavoriteEntity =
        withTimeout(10_000) {
            var row: FavoriteEntity? = dao.findByKey(sourceId, path)
            while (row == null) {
                idleMain()
                delay(50)
                row = dao.findByKey(sourceId, path)
            }
            row
        }

    @Test
    fun toggleFavorite_dir_rowKindFolder_sizeNull() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val vm = FilesViewModel(app)
        val dao = MediaDb.get(app).favoriteDao()
        try {
            vm.toggleFavorite(5L, NvFileEntry(name = "美剧", path = "/nas/美剧", isDir = true, size = 0L))
            val row = awaitRow(dao, 5L, "/nas/美剧")
            assertEquals(FavoriteEntity.KIND_FOLDER, row.kind)
            assertNull("文件夹收藏无 size 概念（恒 null，走媒体库/占位封面）", row.sizeBytes)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun toggleFavorite_video_rowSizeRecorded_kindMovie() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val vm = FilesViewModel(app)
        val dao = MediaDb.get(app).favoriteDao()
        try {
            vm.toggleFavorite(
                5L,
                NvFileEntry(name = "a.mkv", path = "/nas/电影/a.mkv", isDir = false, size = 1_234_567L),
            )
            val row = awaitRow(dao, 5L, "/nas/电影/a.mkv")
            assertEquals(WatchKind.MOVIE.name, row.kind)
            assertEquals(1_234_567L, row.sizeBytes)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun toggleFavorite_audio_rowSizeRecorded_kindAudio() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val vm = FilesViewModel(app)
        val dao = MediaDb.get(app).favoriteDao()
        try {
            vm.toggleFavorite(
                5L,
                NvFileEntry(name = "s.flac", path = "/nas/music/s.flac", isDir = false, size = 8_880L),
            )
            val row = awaitRow(dao, 5L, "/nas/music/s.flac")
            assertEquals(WatchKind.AUDIO.name, row.kind)
            assertEquals(8_880L, row.sizeBytes)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun batchAddFavorites_mixedDirsAndFiles_folderKind_filesSize_dupSecondPassNoGrowth() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val vm = FilesViewModel(app)
        val dao = MediaDb.get(app).favoriteDao()
        try {
            val entries = listOf(
                NvFileEntry(name = "电影", path = "/nas/电影", isDir = true, size = 0L),
                NvFileEntry(name = "a.mkv", path = "/nas/电影/a.mkv", isDir = false, size = 111L),
                NvFileEntry(name = "s.flac", path = "/nas/电影/s.flac", isDir = false, size = 222L),
            )
            vm.batchAddFavorites(6L, entries)
            withTimeout(10_000) {
                while (dao.allForKey(6L).size < 3) {
                    idleMain()
                    delay(50)
                }
            }
            val rows = dao.allForKey(6L).associateBy { it.path }
            assertEquals(FavoriteEntity.KIND_FOLDER, rows.getValue("/nas/电影").kind)
            assertNull(rows.getValue("/nas/电影").sizeBytes)
            assertEquals(WatchKind.MOVIE.name, rows.getValue("/nas/电影/a.mkv").kind)
            assertEquals(111L, rows.getValue("/nas/电影/a.mkv").sizeBytes)
            assertEquals(WatchKind.AUDIO.name, rows.getValue("/nas/电影/s.flac").kind)
            assertEquals(222L, rows.getValue("/nas/电影/s.flac").sizeBytes)
            // 第二轮全重复（含 FOLDER 行）：addIfAbsent 跳过，零新增——键口径与查重双口径未被本任务扰动
            vm.batchAddFavorites(6L, entries)
            // 放行第二轮全部恢复段（含 Toast），落定后断言不增长（本断言对时序不敏感）
            var settles = 0
            while (settles < 20) {
                idleMain()
                delay(20)
                settles++
            }
            assertEquals(3, dao.allForKey(6L).size)
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
