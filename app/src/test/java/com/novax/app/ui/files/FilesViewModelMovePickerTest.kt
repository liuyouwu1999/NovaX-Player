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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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

/**
 * 收藏页与NAS文件管理 T5：「移动到…」目录选择器 VM 状态流转 Robolectric 锚。
 *
 * 覆盖（简报测试锚）：打开（loading → 目录列表，仅目录行）→ 导航（下钻/回根）→ 列目录失败态
 * （error 非空、可重试）→ 关闭（状态清理）；全程不写主浏览状态（_browser 保持 null）。
 * 姿势对齐 [FilesViewModelWriteOpsTest]：真 Room + 真本地文件系统 + 暂停主 Looper 轮询泵消息，
 * 不注入 cipher（picker 链路零账本写入）。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FilesViewModelMovePickerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var app: Context
    private lateinit var db: MediaDb
    private lateinit var root: File
    private var sid: Long = 0
    private lateinit var vm: FilesViewModel

    @Before
    fun setUp(): Unit = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        db = MediaDb.get(app)
        root = tmp.newFolder("local_root")
        File(root, "movies").mkdirs()
        File(root, "tv").mkdirs()
        File(root, "note.dat").writeText("x")   // 非目录：不得出现在选择器里
        sid = db.sourceDao().insert(
            SourceEntity(
                type = SourceType.LOCAL,
                nickname = "local-picker",
                shareOrPath = root.absolutePath,
            ),
        )
        vm = FilesViewModel(app, SavedStateHandle(), NvPlayingKeySource { null })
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
        // 进目录会触发 persistLastDir（viewModelScope 上发了不等结果的 novaxUiPrefs 写入），收尾必须排空，
        // 否则本进程该 DataStore 之后写入全部不返回（根因见 NvRoboDataStoreDrain）
        assertTrue("novaxUiPrefs 写入未在收尾时排空", com.novax.app.NvRoboDataStoreDrain.drain(app))
    }

    /** 主 Looper 消息泵：viewModelScope 恢复段排在暂停主 Looper 上，轮询间逐轮放行 */
    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun awaitPickerIdle() {
        withTimeout(10_000) {
            while (vm.movePicker.value?.loading != false) {
                idleMain()
                delay(50)
            }
        }
    }

    @Test
    fun picker_打开只列目录_导航下钻与回根_关闭清理() = runBlocking {
        assertNull("初始应为 idle", vm.movePicker.value)

        vm.openMovePicker(sid)
        assertNotNull("打开应立即进入 loading 态", vm.movePicker.value)
        awaitPickerIdle()

        val rootState = vm.movePicker.value!!
        assertEquals("", rootState.dirPath)
        assertTrue("面包屑应为空（源根）", rootState.breadcrumb.isEmpty())
        assertNull(rootState.error)
        assertEquals("仅目录行按名称排序", listOf("movies", "tv"), rootState.entries.map { it.name })
        assertTrue("目录行必须标记 isDir", rootState.entries.all { it.isDir })
        assertNull("选择器不得写主浏览状态", vm.browser.value)

        // 下钻
        vm.movePickerNavigate(listOf("movies"))
        awaitPickerIdle()
        val sub = vm.movePicker.value!!
        assertEquals("/movies", sub.dirPath)
        assertEquals(listOf("movies"), sub.breadcrumb)
        assertTrue("空目录无子文件夹", sub.entries.isEmpty())

        // 点面包屑「根」回源根
        vm.movePickerNavigate(emptyList())
        awaitPickerIdle()
        assertEquals("", vm.movePicker.value!!.dirPath)
        assertEquals(2, vm.movePicker.value!!.entries.size)

        // 关闭清理
        vm.closeMovePicker()
        assertNull(vm.movePicker.value)
        assertNull("关闭后主浏览仍未被触碰", vm.browser.value)
    }

    @Test
    fun picker_列目录失败_进入错误态_可重试_关闭复位() = runBlocking {
        vm.openMovePicker(sid)
        awaitPickerIdle()

        // 不存在的子目录：LOCAL 列表失败 → error 态（loading=false）
        vm.movePickerNavigate(listOf("missing"))
        awaitPickerIdle()
        val failed = vm.movePicker.value!!
        assertEquals("/missing", failed.dirPath)
        assertNotNull("失败必须落错误态", failed.error)
        assertTrue("错误态不携带条目", failed.entries.isEmpty())

        // 重试仍失败（同目录），状态不崩
        vm.movePickerRetry()
        awaitPickerIdle()
        assertNotNull(vm.movePicker.value!!.error)

        vm.closeMovePicker()
        assertNull(vm.movePicker.value)
    }

    @Test
    fun picker_jellyfin源不打开() = runBlocking {
        val jfId = db.sourceDao().insert(
            SourceEntity(type = SourceType.JELLYFIN, nickname = "jf", host = "192.168.1.10"),
        )
        withTimeout(10_000) {
            while (vm.sources.value.none { it.id == jfId }) {
                idleMain()
                delay(50)
            }
        }
        vm.openMovePicker(jfId)
        assertNull("Jellyfin 无写能力：选择器不打开", vm.movePicker.value)
    }
}
