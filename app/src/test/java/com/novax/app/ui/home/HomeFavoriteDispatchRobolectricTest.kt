package com.novax.app.ui.home

import android.content.Context
import android.content.Intent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.db.FavoriteEntity
import com.novax.app.data.db.MediaDb
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import com.novax.app.player.PlayerActivity
import com.novax.app.ui.favorites.NvFavoriteRoute
import com.novax.app.ui.favorites.openFavoriteRouted
import com.novax.app.ui.files.NvFilesDeepLink
import kotlinx.coroutines.CoroutineScope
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 首页收藏 rail 点击分流用例（收藏页与NAS文件管理 T7，设计 §5.4——简报不可缩水项）：
 * 共享执行体 [openFavoriteRouted] 三态行为锚——
 * ①FOLDER → NvFilesDeepLink 事件槽（breadcrumb 全段）+ 宿主跳文件 Tab；
 * ②文件 → PlayerActivity 起播（无历史从头播）；③LOCAL 失效文件 → toast 可行动文案
 * **且收藏行原样保留（废除死收藏自动清理的行为锚：永不静默删收藏）**；
 * ④遗留 mock 忽略；⑤不可路由目录 toast。另钉 HomeViewModel.toggleRealFavorite 的
 * sizeBytes 落库（T6 裁决 B）与缺省 null 兼容。
 *
 * 环境变通与 FilesFavoriteWriteRobolectricTest 同款：Keystore 不可用 → 测试缝换软算法
 * （toggle 写路径需要 hmac）；主 Looper 泵驱动 viewModelScope 恢复段。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class HomeFavoriteDispatchRobolectricTest {

    private var cipherOriginal: NvPrivacyCipher? = null

    private fun fakeCipher(): NvPrivacyCipher {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val macKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256")
        return object : NvPrivacyCipher {
            override fun encrypt(plain: String): String? = runCatching {
                val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
                NvPrivacyCrypto.CIPHER_PREFIX + java.util.Base64.getEncoder().encodeToString(c.iv) + ":" +
                    java.util.Base64.getEncoder().encodeToString(c.doFinal(plain.toByteArray()))
            }.getOrNull()
            override fun decrypt(cipherText: String): String? = null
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
        // viewModelScope（Dispatchers.Main）换测试调度器即时执行（UpdateViewModelStateMachineTest
        // 仓内先例），绕开 Robolectric 暂停主 Looper 的泵送不可靠面
        Dispatchers.setMain(kotlinx.coroutines.test.UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        cipherOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
        NvFilesDeepLink.consume()   // 清事件槽防跨用例串扰
        com.novax.app.NvRobolectricSingletonReset.resetDbAndPrivacy()
    }

    /** 等待 VM 侧异步动作落定（Room 异步执行器用轮询兜；Main 已即时执行无 Looper 泵需求） */
    private suspend fun settle() {
        var n = 0
        while (n < 20) { delay(20); n++ }
    }

    private fun favRow(sourceId: Long?, path: String, kind: String) = FavoriteEntity(
        sourceId = sourceId, path = path, title = "t", kind = kind, addedAt = 1L,
    )

    // ---------- ① FOLDER：深链全段跳目录 ----------

    @Test
    fun dispatch_folder_putsDeepLink_fullBreadcrumb_invokesHost() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        dao.insert(favRow(5L, "/nas/电影/合集", FavoriteEntity.KIND_FOLDER))
        val target = NvFilesDeepLink.Target(5L, listOf("电影", "合集"))
        var wentToFiles = 0
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            openFavoriteRouted(
                app, scope,
                favRow(5L, "/nas/电影/合集", FavoriteEntity.KIND_FOLDER),
                folderTarget = target,
                onGoToFiles = { wentToFiles++ },
                missingFileText = "missing",
            )
            settle()
            assertEquals("事件槽收到跳目录目标", target, NvFilesDeepLink.consume())
            assertEquals(1, wentToFiles)
            assertNull("无播放 Activity 起播", Shadows.shadowOf(app as android.app.Application).peekNextStartedActivity())
            assertNotNull("点击跳目录不删收藏", dao.findByKey(5L, "/nas/电影/合集"))
        } finally {
            scope.cancel()
        }
    }

    // ---------- ② 文件：起播，不删收藏 ----------

    @Test
    fun dispatch_file_launchesPlayer_keepsFavorite() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        dao.insert(favRow(5L, "/nas/电影/a.mkv", "MOVIE"))
        // 起播断言须 Activity context（Robolectric 实装了 Application context 无 NEW_TASK
        // 即抛 AndroidRuntimeException 的真机行为；生产调用方传的是 Compose 组合的 Activity context）
        val activity: android.app.Activity = org.robolectric.Robolectric.setupActivity(androidx.activity.ComponentActivity::class.java)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            openFavoriteRouted(
                activity, scope,
                favRow(5L, "/nas/电影/a.mkv", "MOVIE"),
                folderTarget = NvFilesDeepLink.Target(5L, listOf("电影")),
                onGoToFiles = { },
                missingFileText = "missing",
            )
            awaitStartedActivity(activity)
            val intent = Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, intent.component!!.className)
            assertEquals("novax://5/nas/%E7%94%B5%E5%BD%B1/a.mkv", intent.getStringExtra(PlayerActivity.EXTRA_VIDEO_URL))
            assertNotNull("起播失败与否都不删收藏（旧死清理已废除）", dao.findByKey(5L, "/nas/电影/a.mkv"))
        } finally {
            scope.cancel()
        }
    }

    // ---------- ③ LOCAL 失效文件：toast 不删（废除死清理行为锚） ----------

    @Test
    fun dispatch_deadLocalFile_toasts_andNeverDeletesFavorite() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        val missingPath = app.filesDir.absolutePath + "/no/such/missing.mkv"
        dao.insert(favRow(null, missingPath, "MOVIE"))
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            openFavoriteRouted(
                app, scope,
                favRow(null, missingPath, "MOVIE"),
                folderTarget = null,
                onGoToFiles = { },
                missingFileText = "file missing toast text",
            )
            settle()
            assertEquals("toast 可行动文案", "file missing toast text", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertNotNull(
                "行为锚：LOCAL 失效文件点击后收藏行必须保留（旧版在此静默删除）",
                dao.findByKey(null, missingPath),
            )
            assertNull("无 Activity 起播", Shadows.shadowOf(app as android.app.Application).peekNextStartedActivity())
            assertEquals(NvFavoriteRoute.DEAD_LOCAL_FILE, com.novax.app.ui.favorites.favoriteRouteOf(favRow(null, missingPath, "MOVIE"), null))
        } finally {
            scope.cancel()
        }
    }

    // ---------- ④/⑤ mock 忽略 / 不可路由目录 ----------

    @Test
    fun dispatch_mockRow_ignored_unroutableFolder_toasts() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            // mock：遗留假数据收藏——恒忽略
            openFavoriteRouted(
                app, scope,
                favRow(null, "m1", "MOVIE"),
                folderTarget = null,
                onGoToFiles = { },
                missingFileText = "should not toast",
            )
            settle()
            assertNull("mock 行不弹任何提示", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertNull("mock 行不起播", Shadows.shadowOf(app as android.app.Application).peekNextStartedActivity())
            assertNull(NvFilesDeepLink.consume())

            // 目录收藏但目标不可推导（LOCAL 源已删）→ toast，无跳转无起播
            openFavoriteRouted(
                app, scope,
                favRow(null, "/sdcard/gone/合集", FavoriteEntity.KIND_FOLDER),
                folderTarget = null,
                onGoToFiles = { },
                missingFileText = "folder unroutable",
            )
            settle()
            assertEquals("folder unroutable", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertNull(NvFilesDeepLink.consume())
            assertEquals(NvFavoriteRoute.UNROUTABLE, com.novax.app.ui.favorites.favoriteRouteOf(favRow(null, "/sdcard/gone/合集", FavoriteEntity.KIND_FOLDER), null))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun dispatch_localExistingFile_launchesPlayer() = runBlocking {
        // LOCAL 行直播分支（resumeFrom 对 sourceId==null 走 e.path 直起）要求「非 mock 路径」
        // = "/" 开头（Android LOCAL 收藏恒绝对斜杠路径；Windows 盘符路径会被 isMockMediaId
        // 归为 mock）——用 "/" 根路径真实落盘：Linux CI 落 /tmp（runner 可写），Windows 落
        // 当前盘根，语义与真机一致（T7 复审 P3-2 卫生项：勿写盘根 /novax_* 专用目录，
        // CI runner 无根目录写权→FileNotFoundException，v1.0.0.26 tag CI 实证）
        val slashPath = "/tmp/novax_fav_dispatch_tmp/fav_dispatch_existing.mkv"
        val diskFile = java.io.File(slashPath)
        diskFile.parentFile.mkdirs()
        diskFile.writeText("x")
        // 起播断言须 Activity context（同 dispatch_file 注）
        val activity: android.app.Activity = org.robolectric.Robolectric.setupActivity(androidx.activity.ComponentActivity::class.java)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            openFavoriteRouted(
                activity, scope,
                favRow(null, slashPath, "MOVIE"),
                folderTarget = null,
                onGoToFiles = { },
                missingFileText = "missing",
            )
            awaitStartedActivity(activity)
            val intent = Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(slashPath, intent.getStringExtra(PlayerActivity.EXTRA_VIDEO_URL))
            assertTrue(intent.hasExtra(PlayerActivity.EXTRA_POSITION_MS))
        } finally {
            scope.cancel()
            diskFile.delete()
            diskFile.parentFile.delete()
        }
    }

    // ---------- HomeViewModel.toggleRealFavorite：sizeBytes 落库（T6 裁决 B） ----------

    @Test
    fun toggleRealFavorite_sizeBytes_persisted_andDefaultNull() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val dao = MediaDb.get(app).favoriteDao()
        val vm = HomeViewModel(app)
        try {
            vm.toggleRealFavorite(5L, "/nas/a.mkv", "a", "MOVIE", sizeBytes = 404L)
            withTimeout(10_000) {
                while (dao.findByKey(5L, "/nas/a.mkv") == null) { delay(20) }
            }
            assertEquals(404L, dao.findByKey(5L, "/nas/a.mkv")!!.sizeBytes)
            // 旧调用形态（不传）保持兼容：sizeBytes null 落库
            vm.toggleRealFavorite(5L, "/nas/b.mkv", "b", "MOVIE")
            withTimeout(10_000) {
                while (dao.findByKey(5L, "/nas/b.mkv") == null) { delay(20) }
            }
            assertNull(dao.findByKey(5L, "/nas/b.mkv")!!.sizeBytes)
            // 再 toggle 收藏态回退（查有删）
            vm.toggleRealFavorite(5L, "/nas/a.mkv", "a", "MOVIE", sizeBytes = 404L)
            withTimeout(10_000) {
                while (dao.findByKey(5L, "/nas/a.mkv") != null) { delay(20) }
            }
            assertNull(dao.findByKey(5L, "/nas/a.mkv"))
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    // ---------- HomeViewModel.favoriteTargetOf：长按菜单 kind 感知（T7 复审 P1-1 锚） ----------

    /**
     * 首页长按菜单「打开所在文件夹」必须按 kind 传 isFolder（T7 复审 P1-1：第三处调用点
     * 曾漏 kind 导致文件夹收藏落到父目录）。本锚钉死 VM 包装层：FOLDER 收藏=目录本身全段
     * （不 dropLast），文件收藏=父目录——调用方（HomeScreen 菜单）按
     * `fav.kind == FavoriteEntity.KIND_FOLDER` 取值即得正确目标。
     */
    @Test
    fun favoriteTargetOf_folderKind_fullBreadcrumb_fileKind_parent() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = MediaDb.get(app)
        // LOCAL 分支按源根匹配截相对段（favoriteTargetOf :55-63）——须插入真实 LOCAL 源行
        val sid = db.sourceDao().insert(
            com.novax.app.data.db.SourceEntity(
                type = com.novax.app.data.db.SourceType.LOCAL,
                nickname = "movies",
                shareOrPath = "/sdcard/Movies",
            ),
        )
        val vm = HomeViewModel(app)
        // state 用 WhileSubscribed(5_000) 门控——无订阅者时上游 combine（cachedSources
        // 的更新点）不运行。先挂订阅者模拟生产 UI 行为，再等 sourceCount 就绪。
        // （声明在 try 外：Kotlin try 块内局部变量对 finally 不可见）
        val collector = launch { vm.state.collect {} }
        try {
            withTimeout(10_000) {
                // cachedSources 随 combine 链刷新——用公开 state.sourceCount 做就绪信号
                while (vm.state.value.sourceCount < 1) { delay(20) }
            }
            // 文件夹收藏：kind=FOLDER → 跳目录本身全段（不 dropLast）。
            // LOCAL 收藏账本键 = (null, 绝对路径)（mediaKeyOf 口径）——favoriteTargetOf 走
            // sourceId=null 的源根匹配分支，返回 Target(sid, 相对段)。
            val folder = vm.favoriteTargetOf(
                null, "/sdcard/Movies/合集",
                isFolder = true,   // = fav.kind == FavoriteEntity.KIND_FOLDER 的取值
            )!!
            assertEquals("文件夹收藏=目录本身全段（不 dropLast）", listOf("合集"), folder.breadcrumb)
            assertEquals("命中插入的 LOCAL 源", sid, folder.sourceId)
            // 文件收藏：非 FOLDER → 父目录（既有口径回归护栏）
            val file = vm.favoriteTargetOf(
                null, "/sdcard/Movies/合集/a.mkv",
                isFolder = false,  // = 非 FOLDER kind 的取值
            )!!
            assertEquals("文件收藏=父目录（既有口径回归护栏）", listOf("合集"), file.breadcrumb)
            // 长按菜单传参形态的端到端等价：同一收藏行按 kind 取值落地正确目标
            val folderFav = favRow(null, "/sdcard/Movies/合集", FavoriteEntity.KIND_FOLDER)
            val byKind = vm.favoriteTargetOf(
                folderFav.sourceId, folderFav.path,
                folderFav.kind == com.novax.app.data.db.FavoriteEntity.KIND_FOLDER,
            )!!
            assertEquals(listOf("合集"), byKind.breadcrumb)
        } finally {
            collector.cancel()
            vm.viewModelScope.cancel()
        }
    }

    /** 等待起播 Activity 入队（peek 不消费；轮询间泵主线程放行 viewModelScope 恢复段） */
    private suspend fun awaitStartedActivity(activity: android.app.Activity) {
        withTimeout(10_000) {
            while (Shadows.shadowOf(activity).peekNextStartedActivity() == null) {
                delay(20)
            }
        }
    }
}
