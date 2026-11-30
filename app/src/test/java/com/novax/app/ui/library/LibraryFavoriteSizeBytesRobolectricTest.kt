package com.novax.app.ui.library

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.MediaItemEntity
import com.novax.app.data.db.MediaItemWithWatch
import com.novax.app.data.db.MediaKind
import com.novax.app.data.db.ThumbState
import com.novax.app.data.db.WatchKind
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvPrivacyCipher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
 * 媒体库收藏写点 sizeBytes 记账用例（收藏页与NAS文件管理 T6，真 Room 实库 + 真 VM 壳层）：
 *
 * - LibraryViewModel.toggleFavorite（NvFavoriteDirect.toggle 路径）记 sizeBytes=media_items
 *   行自带快照，kind 维持 MOVIE 现状，键口径零改动（本任务只多带字段落库）。
 *
 * 环境变通（测试侧，零生产改动）与文件页同款：Robolectric 无 AndroidKeyStore → 反射换
 * [NvFavoriteDirect.CIPHER] 为固定密钥软算法（@AfterClass 还原）；不用 TestDispatcher.setMain
 * （Unconfined 恢复流会带上 Room 事务线程），保持生产同构 Dispatchers.Main + 轮询间 idle()
 * 泵暂停主 Looper。详 FilesFavoriteWriteRobolectricTest kdoc。
 *
 * 不插 sources 行：mediaKeyOf 对未知源恒走 (sourceId, path) 直连键（确定性映射）。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class LibraryFavoriteSizeBytesRobolectricTest {

    private var cipherOriginal: NvPrivacyCipher? = null

    @Before
    fun setUp() {
        cipherOriginal = NvFavoriteCipherTestSeam.swapWith(
            object : NvPrivacyCipher {
                private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
                private val macKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256")
                override fun encrypt(plain: String): String? = runCatching {
                    val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
                    com.novax.app.data.privacy.NvPrivacyCrypto.CIPHER_PREFIX +
                        java.util.Base64.getEncoder().encodeToString(c.iv) + ":" +
                        java.util.Base64.getEncoder().encodeToString(c.doFinal(plain.toByteArray()))
                }.getOrNull()
                override fun decrypt(cipherText: String): String? = null   // 壳层用例不解密（无读链路）
                override fun hmac(plain: String): String =
                    Mac.getInstance("HmacSHA256").run { init(macKey); doFinal(plain.toByteArray()) }
                        .joinToString("") { "%02x".format(it) }
            },
        )
    }

    @After
    fun tearDown() {
        cipherOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
    }

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun mediaRow(
        sourceId: Long,
        path: String,
        name: String,
        sizeBytes: Long,
    ) = MediaItemEntity(
        sourceId = sourceId,
        path = path,
        name = name,
        nameLower = name.lowercase(),
        sizeBytes = sizeBytes,
        mtimeMs = 100L,
        kind = MediaKind.VIDEO,
        thumbState = ThumbState.NONE.name,
        addedAt = 1L,
    )

    @Test
    fun toggleFavorite_recordsSizeBytes_fromMediaRow() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = LibraryViewModel(app)
        val db = MediaDb.get(app)
        try {
            val row = mediaRow(sourceId = 9L, path = "/nas/movies/big.mkv", name = "big.mkv", sizeBytes = 4_000_000_000L)
            db.mediaItemDao().upsertAll(listOf(row))
            vm.toggleFavorite(MediaItemWithWatch(item = row, wPos = null, wDur = null))
            val fav = withTimeout(10_000) {
                var r: FavoriteEntity? = db.favoriteDao().findByKey(9L, "/nas/movies/big.mkv")
                while (r == null) {
                    idleMain()
                    delay(50)
                    r = db.favoriteDao().findByKey(9L, "/nas/movies/big.mkv")
                }
                r
            }
            assertEquals(WatchKind.MOVIE.name, fav.kind)   // kind 维持现状（媒体库条目非目录）
            assertEquals(4_000_000_000L, fav.sizeBytes)    // media_items 行自带快照照记
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
