package com.novax.app.ui.files

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.novax.app.data.db.MediaDb
import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.fileops.NvPlayingKeySource
import com.novax.app.data.privacy.NvFavoriteCipherTestSeam
import com.novax.app.data.privacy.NvPrivacyCipher
import com.novax.app.data.privacy.NvPrivacyCrypto
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 文件页多选进入口径（2026-12-24 顶栏常驻「多选」入口）：顶栏进入不预选任何条目；长按进入
 * 预选被长按的那一项；两条路都快照过滤/搜索态供退出恢复。姿势对齐 [FilesViewModelMovePickerTest]。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FilesSelectionModeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var app: Context
    private lateinit var db: MediaDb
    private lateinit var vm: FilesViewModel
    private var sid: Long = 0
    private var cipherOriginal: NvPrivacyCipher? = null

    @Before
    fun setUp(): Unit = runBlocking {
        // 列目录会读收藏表打星标：Robolectric 无 AndroidKeyStore，真 cipher 必抛，
        // 异步抛在收尾后会让测试进程异常退出（姿势对齐 FilesViewModelWriteOpsTest，换入软算法）
        cipherOriginal = NvFavoriteCipherTestSeam.swapWith(fakeCipher())
        app = ApplicationProvider.getApplicationContext()
        db = MediaDb.get(app)
        val root = tmp.newFolder("sel_root")
        File(root, "movies").mkdirs()
        // 夹具只用 .dat：视频扩展名会触发后台抽缩略图，Robolectric 下把测试进程带崩
        //（姿势对齐 FilesViewModelWriteOpsTest）；多选逻辑与文件类型无关
        File(root, "a.dat").writeText("x")
        sid = db.sourceDao().insert(
            SourceEntity(
                type = SourceType.LOCAL,
                nickname = "local-selection",
                shareOrPath = root.absolutePath,
            ),
        )
        vm = FilesViewModel(app, SavedStateHandle(), NvPlayingKeySource { null }, fakeCipher())
        withTimeout(10_000) {
            while (vm.sources.value.none { it.id == sid }) {
                idleMain()
                delay(50)
            }
        }
        vm.listDir(sid, emptyList())
        withTimeout(10_000) {
            while (vm.browser.value?.loading != false || vm.browser.value?.entries.isNullOrEmpty()) {
                idleMain()
                delay(50)
            }
        }
        Unit
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        try {
            // 本用例插的源自己删：MediaDb 是进程级单例，同沙箱里后序用例的精确计数断言
            //（FilesViewModelKeepExistingEndToEndTest「仅一行」）会被残留行打红——2026-12-24 全量首跑实测
            runBlocking { db.sourceDao().deleteById(sid) }
            // listDir 会触发 persistLastDir，收尾必须排空（根因见 NvRoboDataStoreDrain）
            assertTrue("novaxUiPrefs 写入未在收尾时排空", com.novax.app.NvRoboDataStoreDrain.drain(app))
        } finally {
            // 排空失败也要还原 cipher 测试缝，否则残留的 fake 会带进后面的用例类
            cipherOriginal?.let { NvFavoriteCipherTestSeam.restore(it) }
            cipherOriginal = null
        }
    }

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** 固定密钥软算法（本用例不做账本读写，只为解锁收藏表读取；写法同 FilesViewModelWriteOpsTest） */
    private fun fakeCipher(): NvPrivacyCipher {
        val key = SecretKeySpec(ByteArray(32) { 0x11 }, "AES")
        val macKey = SecretKeySpec(ByteArray(32) { (it + 0x22).toByte() }, "HmacSHA256")
        return object : NvPrivacyCipher {
            override fun encrypt(plain: String): String? = runCatching {
                val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
                NvPrivacyCrypto.CIPHER_PREFIX + Base64.getEncoder().encodeToString(c.iv) + ":" +
                    Base64.getEncoder().encodeToString(c.doFinal(plain.toByteArray()))
            }.getOrNull()
            override fun decrypt(cipherText: String): String? = runCatching {
                require(cipherText.startsWith(NvPrivacyCrypto.CIPHER_PREFIX))
                val parts = cipherText.removePrefix(NvPrivacyCrypto.CIPHER_PREFIX).split(":")
                require(parts.size == 2)
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])))
                String(c.doFinal(Base64.getDecoder().decode(parts[1])))
            }.getOrNull()
            override fun hmac(plain: String): String =
                Mac.getInstance("HmacSHA256").run { init(macKey); doFinal(plain.toByteArray()) }
                    .joinToString("") { "%02x".format(it) }
        }
    }

    @Test
    fun `顶栏多选入口_进入多选但不预选`() {
        val before = vm.browser.value!!
        assertFalse(before.selectionMode)

        vm.enterSelectionModeEmptySelection()

        val s = vm.browser.value!!
        assertTrue(s.selectionMode)
        assertTrue(s.selectedPaths.isEmpty())
        // 快照过滤/搜索态：退出时据此恢复
        assertEquals(
            NvListQuery(enabledTypes = before.enabledTypes, searchQuery = before.searchQuery, searchActive = before.searchActive),
            s.preSelectionQuery,
        )

        // 空选态下照常可勾选
        val file = s.entries.first { !it.isDir }
        vm.toggleSelected(file.path)
        assertEquals(setOf(file.path), vm.browser.value!!.selectedPaths)

        vm.exitSelectionMode()
        assertFalse(vm.browser.value!!.selectionMode)
        assertTrue(vm.browser.value!!.selectedPaths.isEmpty())
    }

    @Test
    fun `长按多选入口_预选被长按的那一项`() {
        val file = vm.browser.value!!.entries.first { !it.isDir }

        vm.enterSelectionMode(file)

        val s = vm.browser.value!!
        assertTrue(s.selectionMode)
        assertEquals(setOf(file.path), s.selectedPaths)
    }
}
