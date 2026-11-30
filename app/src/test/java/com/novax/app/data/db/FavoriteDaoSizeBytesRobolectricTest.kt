package com.novax.app.data.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * FavoriteDao.updateSizeBytes 回填用例（收藏页与NAS文件管理 T6，真 Room 实库）：
 * 收藏页 stat 兜底与文件页列目录懒自愈（T7 消费）按 (sourceId, path) 存储键回填 sizeBytes。
 *
 * - 命中改写（含回填 null 的重置语义）；
 * - 未命中零行更新、不抛（老收藏已被删除等场景静默放过）；
 * - LOCAL 收藏（sourceId=null）走 IS 空安全比较，同样命中；
 * - 密文行（path=HMAC hex、pathCipher 非空）按存储键（hash）回填——T6 口径：本查询不做
 *   双口径展开，调用方传行内现存 path 值即可（与 findByKey 同键口径）。
 *
 * 实库形态沿 FilesViewModelKeepExistingEndToEndTest 先例：MediaDb.get 单例（每用例独立
 * Robolectric 环境=全新库文件），不走内存库（仓内无该先例）。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FavoriteDaoSizeBytesRobolectricTest {

    @Test
    fun updateSizeBytes_hit_rewritesRow_andBackToNull() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        dao.insert(
            FavoriteEntity(
                sourceId = 3L, path = "/nas/movies/a.mkv", title = "a",
                kind = "MOVIE", addedAt = 1L,
            ),
        )
        assertNull(dao.findByKey(3L, "/nas/movies/a.mkv")!!.sizeBytes)
        dao.updateSizeBytes(3L, "/nas/movies/a.mkv", 987_654_321L)
        assertEquals(987_654_321L, dao.findByKey(3L, "/nas/movies/a.mkv")!!.sizeBytes)
        dao.updateSizeBytes(3L, "/nas/movies/a.mkv", null)   // SQL 同式支持置回 null
        assertNull(dao.findByKey(3L, "/nas/movies/a.mkv")!!.sizeBytes)
    }

    @Test
    fun updateSizeBytes_miss_isSilent_zeroRows() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        dao.updateSizeBytes(42L, "/no/such/path", 1L)   // 未命中：不抛、零行
        dao.insert(
            FavoriteEntity(
                sourceId = 7L, path = "/nas/b.mkv", title = "b",
                kind = "MOVIE", addedAt = 2L,
            ),
        )
        dao.updateSizeBytes(42L, "/no/such/path", 1L)   // 已有行不受无关键扰动
        assertNull(dao.findByKey(7L, "/nas/b.mkv")!!.sizeBytes)
    }

    @Test
    fun updateSizeBytes_localNullSourceId_keyMatches() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        dao.insert(
            FavoriteEntity(
                sourceId = null, path = "/sdcard/movies/a.mkv", title = "a",
                kind = "MOVIE", addedAt = 3L,
            ),
        )
        dao.updateSizeBytes(null, "/sdcard/movies/a.mkv", 12345L)   // LOCAL 键 sourceId=null
        assertEquals(12345L, dao.findByKey(null, "/sdcard/movies/a.mkv")!!.sizeBytes)
    }

    @Test
    fun updateSizeBytes_cipherRow_byStoredHashKey_updates() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        val hashPath = "b".repeat(64)   // 密文行 path = HMAC hex 形态
        dao.insert(
            FavoriteEntity(
                sourceId = 7L, path = hashPath, title = "enc-title",
                kind = "MOVIE", addedAt = 4L, pathCipher = "enc-path",
            ),
        )
        // 密文行 sizeBytes 照记（明文数值不含隐私）；T7 回填传行内存储键（hash），不做双口径展开
        dao.updateSizeBytes(7L, hashPath, 555L)
        assertEquals(555L, dao.findByKey(7L, hashPath)!!.sizeBytes)
        assertEquals("enc-path", dao.findByKey(7L, hashPath)!!.pathCipher)   // 密文列不受扰动
    }
}
