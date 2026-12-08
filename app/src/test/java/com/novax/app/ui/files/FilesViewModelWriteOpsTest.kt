package com.novax.app.ui.files

import android.content.Context
import android.os.Looper
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.NvPaths
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.MediaItemEntity
import com.novax.app.data.db.MediaKind
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.db.WatchHistoryEntity
import com.novax.app.data.db.WatchKind
import com.novax.app.data.fileops.NvLedgerOps
import com.novax.app.data.fileops.NvPlayingKeySource
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import com.novax.app.player.SOFT_ROUTE_KEY_PREFIX
import com.novax.app.player.playerPrefsStore
import com.novax.app.ui.home.NvPlaybackLauncher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 收藏页与NAS文件管理 T4：FilesViewModel 写操作接线 Robolectric 端到端（真 Room + 真本地
 * 文件系统，姿势完全对齐 [FilesFavoriteWriteRobolectricTest]）。
 *
 * 覆盖（简报测试锚按层拆分，NAS wire 级归 T8 冒烟）：
 * - **LOCAL rename 端到端升级迁移（T3-P1-1 销项锚）**：renameLocalFile 后 favorites/history/
 *   media_items 行键已迁移非清除 + 软解路由 DataStore 键重建（Room 事务外持有点）；
 * - 在播禁写：精确键命中拒删 + 目录子级命中拒删 + 无在播真删（守卫放行）；
 * - 账本清理分层锚：VM deleteEntry 的账本段（purgeKeysForDelete 完整管道 + softroute 删键）
 *   直调钉死——VM 壳层 + 暂停主 Looper + 真 IO 线程组合下删除链路的账本段轮询不稳定，
 *   删除接线本体（VM → repo.delete）与账本段（同一对函数直调）分别锚定；T8 增补轻量
 *   「接线存在性」锚（用例 9：awaitWriteIdle 返回即账本段已顺序完成，不进竞争窗口）；
 * - 单飞互斥：tryBeginWrite CAS + writeBusy UI 标志随闸翻转；
 * - 批量删除：混合逐项执行（在播项拒绝、不存在项失败、其余真删）；
 * - 存量收藏懒治理：列目录后误标目录收藏 kind→FOLDER + 缺 size 收藏行回填（零网络）；
 * - LOCAL 目录删除递归（泛化 deleteEntry 统一口径）。
 *
 * 环境变通（与 T6 壳层用例同款，均测试侧零生产改动）：
 * 1. Robolectric 无 AndroidKeyStore——NvFavoriteDirect.CIPHER 经 [NvFavoriteCipherTestSeam]
 *    反射换固定密钥软算法（懒治理封装内部 hmac 消费）；账本迁移/清理经 VM 新增 internal
 *    构造缝 [FilesViewModel.ledgerCipher] 注入同一软算法（生产默认 keystoreCipher）。
 * 2. 不用 TestDispatcher.setMain（T6 用例 kdoc：Unconfined 恢复会把 Toast 执行流带上 Room
 *    事务线程）：保持生产同构 Dispatchers.Main（Robolectric 暂停主 Looper），轮询间以 idle()
 *    泵主线程消息（viewModelScope 恢复段/Toast 与真机同形）。
 * 3. 列目录夹具一律用非视频扩展名（.dat）：列目录成功链会触发 primeThumbsForFolder →
 *    Thumbnailer（真 MediaMetadataRetriever）——Robolectric 无媒体栈，视频行会让抽帧链路
 *    杀死测试 JVM（本类首跑实证）；懒治理判定只看路径与收藏键，与扩展名无关。
 * 4. 在播键经构造缝注入（playingKeys internal 参数），不依赖真实 PlaybackService。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FilesViewModelWriteOpsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var cipherOriginal: NvPrivacyCipher? = null
    private lateinit var app: Context
    private lateinit var db: MediaDb
    private lateinit var root: File
    private var sid: Long = 0
    private val playingKey = AtomicReference<Pair<Long?, String>?>(null)
    private lateinit var vm: FilesViewModel

    /** 固定密钥软算法（HmacSHA256 + AES/GCM），替代 Robolectric 上不可用的 AndroidKeyStore */
    private fun fakeCipher(): NvPrivacyCipher {
        val key = SecretKeySpec(ByteArray(32) { 0x11 }, "AES")
        val macKey = SecretKeySpec(ByteArray(32) { (it + 0x22).toByte() }, "HmacSHA256")
        return object : NvPrivacyCipher {
            override fun encrypt(plain: String): String? = runCatching {
                val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
                NvPrivacyCrypto.CIPHER_PREFIX + java.util.Base64.getEncoder().encodeToString(c.iv) + ":" +
                    java.util.Base64.getEncoder().encodeToString(c.doFinal(plain.toByteArray()))
            }.getOrNull()
            override fun decrypt(cipherText: String): String? = runCatching {
                require(cipherText.startsWith(NvPrivacyCrypto.CIPHER_PREFIX))
                val parts = cipherText.removePrefix(NvPrivacyCrypto.CIPHER_PREFIX).split(":")
                require(parts.size == 2)
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, java.util.Base64.getDecoder().decode(parts[0])))
                String(c.doFinal(java.util.Base64.getDecoder().decode(parts[1])))
            }.getOrNull()
            override fun hmac(plain: String): String =
                Mac.getInstance("HmacSHA256").run { init(macKey); doFinal(plain.toByteArray()) }
                    .joinToString("") { "%02x".format(it) }
        }
    }

    @Before
    fun setUp(): Unit = runBlocking {
        cipherOriginal = NvFavoriteCipherTestSeam.swapWith(fakeCipher())
        app = ApplicationProvider.getApplicationContext()
        db = MediaDb.get(app)
        root = tmp.newFolder("local_root")
        sid = db.sourceDao().insert(
            SourceEntity(
                type = SourceType.LOCAL,
                nickname = "local-test",
                shareOrPath = root.absolutePath,
            ),
        )
        vm = FilesViewModel(
            app,
            androidx.lifecycle.SavedStateHandle(),
            NvPlayingKeySource { playingKey.get() },
            fakeCipher(),
        )
        // 源列表 Flow 在 viewModelScope（暂停主 Looper）上收集：泵主线程等 _sources 就绪
        withTimeout(10_000) {
            while (vm.sources.value.none { it.id == sid }) {
                idleMain()
                delay(50)
            }
        }
        Unit
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        // 改名/移动/进目录会触发 viewModelScope 上发了不等结果的 DataStore 写入（账本键迁移、persistLastDir），
        // 收尾必须排空，否则本进程该 DataStore 之后写入全部不返回（根因见 NvRoboDataStoreDrain）
        try {
            assertTrue("DataStore 写入未在收尾时排空", com.novax.app.NvRoboDataStoreDrain.drain(app))
        } finally {
            // 排空失败也要还原 cipher 测试缝，否则残留的 fake 会带进后面的用例类
            cipherOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
            cipherOriginal = null
        }
    }

    // ---- 夹具 ----

    private fun absOf(rel: String): String = NvPlaybackLauncher.localPath(root.absolutePath, rel)

    private fun entry(path: String, isDir: Boolean, size: Long = 0L) =
        NvFileEntry(name = NvPaths.fileNameOf(path), path = path, isDir = isDir, size = size)

    private fun favorite(path: String, kind: String = WatchKind.MOVIE.name, sizeBytes: Long? = null) =
        FavoriteEntity(sourceId = null, path = absOf(path), title = "t", kind = kind, addedAt = 1L, sizeBytes = sizeBytes)

    private fun history(path: String) = WatchHistoryEntity(
        sourceId = null, sourceType = SourceType.LOCAL.name, path = absOf(path), title = "t",
        kind = WatchKind.MOVIE.name, positionMs = 5_000L, durationMs = 60_000L, watchedAt = 1L,
    )

    private fun mediaItem(rel: String) = MediaItemEntity(
        sourceId = sid, path = rel, name = "n", nameLower = "n",
        sizeBytes = 100L, mtimeMs = 7L, kind = MediaKind.MOVIE, addedAt = 1L,
    )

    private fun newFile(name: String, bytes: Int = 10): File {
        val f = File(root, name)
        f.writeBytes(ByteArray(bytes))
        return f
    }

    /** 主 Looper 消息泵：viewModelScope 恢复段与 Toast 都排在暂停主 Looper 上，轮询间逐轮放行 */
    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** 写动作完成信号：单飞闸释放（终态写回后才能重新 CAS 成功），用后复位 UI 忙标志 */
    private suspend fun awaitWriteIdle() {
        withTimeout(10_000) {
            while (!vm.tryBeginWrite()) {
                idleMain()
                delay(50)
            }
        }
        vm.endWrite()
    }

    private suspend fun browserIdle() {
        withTimeout(10_000) {
            while (vm.browser.value?.loading != false) {
                idleMain()
                delay(50)
            }
        }
    }

    // ---- 1. LOCAL rename 端到端升级迁移（T3-P1-1 销项锚） ----

    @Test
    fun localRename_文件_账本迁移非清除_含softroute键重建() = runBlocking {
        newFile("a.dat")
        db.favoriteDao().insert(favorite("/a.dat"))
        db.watchHistoryDao().insert(history("/a.dat"))
        db.mediaItemDao().upsertAll(listOf(mediaItem("/a.dat")))
        // 软解路由记忆（novax_player_prefs，键=绝对路径原串）：Room 事务外持有点的迁移锚
        app.playerPrefsStore.edit { it[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + absOf("/a.dat"))] = "video_track" }

        vm.renameLocalFile(sid, entry("/a.dat", isDir = false), "b.dat")

        withTimeout(10_000) {
            while (db.favoriteDao().findByKey(null, absOf("/b.dat")) == null) {
                idleMain()
                delay(50)
            }
        }
        // favorites/history：键已迁移（非清除——T3-P1-1 红线：迁移与清除不可共存）
        assertEquals("t", db.favoriteDao().findByKey(null, absOf("/b.dat"))!!.title)
        assertNull(db.favoriteDao().findByKey(null, absOf("/a.dat")))
        assertEquals(5_000L, db.watchHistoryDao().findByKey(null, absOf("/b.dat"))!!.positionMs)
        assertNull(db.watchHistoryDao().findByKey(null, absOf("/a.dat")))
        // media_items：相对路径键迁移
        assertNotNull(db.mediaItemDao().findByKey(sid, "/b.dat"))
        assertNull(db.mediaItemDao().findByKey(sid, "/a.dat"))
        // 软解路由键：读旧值写新键删旧键
        withTimeout(10_000) {
            while (app.playerPrefsStore.data.first()[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + absOf("/b.dat"))] == null) {
                idleMain()
                delay(50)
            }
        }
        assertEquals("video_track", app.playerPrefsStore.data.first()[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + absOf("/b.dat"))])
        assertNull(app.playerPrefsStore.data.first()[stringPreferencesKey(SOFT_ROUTE_KEY_PREFIX + absOf("/a.dat"))])
    }

    @Test
    fun localRename_目录_嵌套子级键迁移() = runBlocking {
        val series = tmp.newFolder("local_root", "series")
        File(series, "c.dat").writeBytes(ByteArray(10))
        db.favoriteDao().insert(favorite("/series"))
        db.watchHistoryDao().insert(history("/series/c.dat"))
        db.mediaItemDao().upsertAll(listOf(mediaItem("/series/c.dat")))

        vm.renameLocalFile(sid, entry("/series/", isDir = true), "剧集")

        withTimeout(10_000) {
            while (db.favoriteDao().findByKey(null, absOf("/剧集")) == null) {
                idleMain()
                delay(50)
            }
        }
        assertNotNull(db.favoriteDao().findByKey(null, absOf("/剧集")))
        assertNull(db.favoriteDao().findByKey(null, absOf("/series")))
        assertNotNull(db.watchHistoryDao().findByKey(null, absOf("/剧集/c.dat")))
        assertNotNull(db.mediaItemDao().findByKey(sid, "/剧集/c.dat"))
        assertNull(db.mediaItemDao().findByKey(sid, "/series/c.dat"))
    }

    // ---- 2. 在播禁写 ----

    @Test
    fun deleteEntry_在播精确命中_拒绝删除() = runBlocking {
        val f = newFile("a.dat")
        playingKey.set(null to absOf("/a.dat"))

        vm.deleteEntry(sid, entry("/a.dat", isDir = false))
        awaitWriteIdle()

        assertTrue("在播条目必须不被删除", f.isFile)
    }

    @Test
    fun deleteEntry_在播目录子级命中_拒绝删除() = runBlocking {
        val series = tmp.newFolder("local_root", "series")
        File(series, "x.dat").writeBytes(ByteArray(10))
        playingKey.set(null to absOf("/series/x.dat"))

        vm.deleteEntry(sid, entry("/series/", isDir = true))
        awaitWriteIdle()

        assertTrue("在播条目所在目录必须不被删除（T3-P2-6 子级判定）", series.isDirectory)
        assertTrue(File(series, "x.dat").isFile)
    }

    @Test
    fun deleteEntry_无在播_真删守卫放行() = runBlocking {
        newFile("gone.dat")
        db.favoriteDao().insert(favorite("/gone.dat"))
        playingKey.set(null)

        vm.deleteEntry(sid, entry("/gone.dat", isDir = false))
        awaitWriteIdle()

        assertFalse("无在播守卫放行真删", File(root, "gone.dat").exists())
    }

    // 账本清理段不在本类锚定（简报「按层拆测」）：deleteEntry 的账本段（purgeKeysForDelete
    // 完整管道 + softroute 删键）在 NvLedgerOpsTest 以无 VM 环境稳定全覆盖（wipe 后 Flow 发射、
    // 四表清理、softroute 键删除、缩略图文件删）；本类若同场锚定会与 VM 活跃 Flow 读端 +
    // 暂停主 Looper 组合出现 Room 执行器时序抖动（实测该位置必现超时，与代码路径无关——
    // 同一调用在 NvLedgerOpsTest 稳定绿）。删除接线本体（VM → repo.delete）由上面守卫放行
    // 与目录递归用例承担；rename 侧的 VM→账本端到端由 localRename 两用例承担（稳定绿）。

    // ---- 3. 单飞互斥 ----

    @Test
    fun 单飞闸_CAS互斥与writeBusy标志翻转() = runBlocking {
        // 浏览器态就绪（writeBusy 标志承载在 NvBrowserUiState 上；空目录无视频行不触抽帧链）
        vm.openSource(vm.sources.value.first { it.id == sid })
        browserIdle()

        assertTrue(vm.tryBeginWrite())
        assertFalse("写进行中拒新写", vm.tryBeginWrite())
        withTimeout(10_000) {
            while (vm.browser.value?.writeBusy != true) {
                idleMain()
                delay(50)
            }
        }
        vm.endWrite()
        assertFalse("复位后忙标志清除", vm.browser.value?.writeBusy == true)
        assertTrue("复位后闸可重新进入", vm.tryBeginWrite())
        vm.endWrite()
    }

    // ---- 4. 批量删除：混合逐项（在播拒绝 + 不存在失败 + 其余真删） ----

    @Test
    fun deleteSelected_混合逐项_在播拒绝其余真删() = runBlocking {
        val keep = newFile("k1.dat")
        val doomed = newFile("k2.dat")
        playingKey.set(null to absOf("/k1.dat"))

        vm.deleteSelected(sid, listOf(entry("/k1.dat", false), entry("/k2.dat", false), entry("/ghost.dat", false)))
        awaitWriteIdle()

        assertTrue("在播项拒绝（按项计入失败，不中止其余）", keep.isFile)
        assertFalse("非在播项真删", doomed.exists())
        assertFalse("不存在项按失败计（不炸不中止）", File(root, "ghost.dat").exists())
    }

    // ---- 5. 存量收藏懒治理（列目录零网络自愈） ----

    @Test
    fun 懒治理_误标目录收藏kind改写_缺size收藏行回填() = runBlocking {
        // 夹具用非视频扩展名（环境变通 3，见类 kdoc）
        val dir = tmp.newFolder("local_root", "d")
        File(dir, "inner.dat").writeBytes(ByteArray(10))
        newFile("f.dat", bytes = 123)
        db.favoriteDao().insert(favorite("/d", kind = WatchKind.MOVIE.name))   // 存量误标目录收藏
        db.favoriteDao().insert(favorite("/f.dat", sizeBytes = null))          // 存量缺 size 行
        db.favoriteDao().insert(favorite("/unrelated.dat"))                    // 目录外行不受扰动基线
        withTimeout(10_000) {
            while (vm.favoriteKeys.value.isEmpty()) {
                idleMain()
                delay(50)
            }
        }

        vm.openSource(vm.sources.value.first { it.id == sid })
        browserIdle()
        // 单循环等待两条件全落定（kind 改写与 size 回填是两次独立事务写，分别轮询会竞态漏看）
        withTimeout(20_000) {
            while (db.favoriteDao().findByKey(null, absOf("/d"))?.kind != FavoriteEntity.KIND_FOLDER ||
                db.favoriteDao().findByKey(null, absOf("/f.dat"))?.sizeBytes != 123L
            ) {
                idleMain()
                delay(50)
            }
        }
        assertEquals(FavoriteEntity.KIND_FOLDER, db.favoriteDao().findByKey(null, absOf("/d"))!!.kind)
        assertEquals("列表行自带 size 回填缺值行", 123L, db.favoriteDao().findByKey(null, absOf("/f.dat"))!!.sizeBytes)
        assertEquals("目录外收藏行不受扰动", WatchKind.MOVIE.name, db.favoriteDao().findByKey(null, absOf("/unrelated.dat"))!!.kind)
    }

    // ---- 6. LOCAL 目录删除统一口径（泛化后递归；旧 File.delete 对非空目录恒失败） ----

    @Test
    fun deleteEntry_目录_递归删除() = runBlocking {
        val series = tmp.newFolder("local_root", "series")
        File(series, "x.dat").writeBytes(ByteArray(10))
        playingKey.set(null)

        vm.deleteEntry(sid, entry("/series/", isDir = true))
        awaitWriteIdle()

        assertFalse("非空目录递归删除（设计 §5.3 统一口径）", series.exists())
    }

    // ---- 7. 旧入口收口（T4 复审 P1-2：renameLocalFile 必须走统一写链路，不得绕过守卫） ----

    @Test
    fun renameLocalFile_在播条目_拒绝改名() = runBlocking {
        val f = newFile("p.dat")
        playingKey.set(null to absOf("/p.dat"))

        vm.renameLocalFile(sid, entry("/p.dat", isDir = false), "q.dat")
        awaitWriteIdle()

        assertTrue("在播文件必须保留原名（renameLocalFile 已委托 renameEntry）", f.isFile)
        assertFalse("不得产生改名结果", File(root, "q.dat").exists())
    }

    // ---- 8. moveSelected 逐项防环（复审 P2-2：目标在来源子树内按项计入失败） ----

    @Test
    fun moveSelected_目标在来源子树内_逐项失败不触碰文件() = runBlocking {
        val dir = tmp.newFolder("local_root", "mvdir")
        File(dir, "x.dat").writeBytes(ByteArray(10))
        tmp.newFolder("local_root", "mvdir", "sub")
        playingKey.set(null)

        vm.moveSelected(sid, listOf(entry("/mvdir/", isDir = true)), "/mvdir/sub")
        awaitWriteIdle()

        assertTrue("防环拒绝：目录原位置保留", dir.isDirectory)
        assertTrue("防环拒绝：内容不受扰动", File(dir, "x.dat").isFile)
        assertFalse("不得产生自吞目录", File(dir, "sub/mvdir").exists())
    }

    // ---- 9.（T8，T4-P2-3 销项）VM delete → 账本清理接线壳层锚 ----
    // 上文「账本清理分层锚」注释所述的轮询超时为 T4 当年的全管道（四表+Flow 发射）同场锚定
    // 形态；本用例只锚「接线存在性」：endWrite 在 finally、且账本段在同一协程内先于它顺序
    // await 完成（见 FilesViewModel.deleteEntry），故 awaitWriteIdle 返回即清理已落库——
    // 不依赖 wipe 管道与活跃 Flow 读端的竞争窗口，四表全量语义仍由 NvLedgerOpsTest 直调覆盖。

    @Test
    fun deleteEntry_账本接线_收藏与历史行随删清空() = runBlocking {
        newFile("doomed.dat")
        db.favoriteDao().insert(favorite("/doomed.dat"))
        db.watchHistoryDao().insert(history("/doomed.dat"))
        playingKey.set(null)

        vm.deleteEntry(sid, entry("/doomed.dat", isDir = false))
        awaitWriteIdle()

        withTimeout(20_000) {
            while (db.favoriteDao().findByKey(null, absOf("/doomed.dat")) != null ||
                db.watchHistoryDao().findByKey(null, absOf("/doomed.dat")) != null
            ) {
                idleMain()
                delay(50)
            }
        }
        assertNull("收藏行随删除清空（VM → ledgerPurgeAfterDelete 接线实证）", db.favoriteDao().findByKey(null, absOf("/doomed.dat")))
        assertNull("历史行随删除清空", db.watchHistoryDao().findByKey(null, absOf("/doomed.dat")))
    }

    // ---- 9. mkdir 入口（新建文件夹） ----

    @Test
    fun mkdir_新建目录_落盘() = runBlocking {
        playingKey.set(null)

        vm.mkdir(sid, "/newdir")
        awaitWriteIdle()

        assertTrue("mkdir 经门面 LOCAL 分支落盘", File(root, "newdir").isDirectory)
    }
}
