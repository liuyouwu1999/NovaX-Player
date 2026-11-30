package com.novax.app.data.update

import android.app.Application
import android.app.DownloadManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.novax.app.data.update.NvReleaseAsset
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * UpdateDownloader 真实现的落盘与请求细节（spec 2026-11-24 §4.1/§4.3）：Robolectric 真实临时目录 +
 * ShadowDownloadManager 截获入队请求。状态机编排见 UpdateViewModelStateMachineTest（那边用 fake）。
 */
@RunWith(RobolectricTestRunner::class)
class UpdateDownloaderTest {

    private val downloader = UpdateDownloader(ApplicationProvider.getApplicationContext())

    private val dm: DownloadManager
        get() = ApplicationProvider.getApplicationContext<Application>()
            .getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private val dir: File get() = File(
        ApplicationProvider.getApplicationContext<Application>().getExternalFilesDir(null),
        "update",
    ).apply { mkdirs() }

    private val assetName = "NovaX-1.0.0.2-arm64-v8a.apk"
    private val asset = NvReleaseAsset(
        assetName,
        "https://github.com/example/player/releases/download/v1.0.0.2/$assetName",
    )

    private fun done(file: File) = UpdateDmState(
        status = DownloadManager.STATUS_SUCCESSFUL,
        bytesSoFar = 4,
        totalBytes = 4,
        localPath = file.absolutePath,
    )

    // ---------------- 入队请求 ----------------

    /** 取回截获到的入队请求（外层 shadowOf 取系统下载器的影子，内层取 Request 的影子） */
    private fun requestOf(id: Long) = shadowOf(shadowOf(dm).getRequest(id))

    @Test
    fun `入队地址按源加镜像前缀 直连原样`() {
        val mirrored = requestOf(downloader.enqueue(asset, "v1.0.0.2", "https://gh-proxy.com", 0))
        assertEquals("https://gh-proxy.com/${asset.url}", mirrored.uri.toString())
        val direct = requestOf(downloader.enqueue(asset, "v1.0.0.2", sourceIndex = 2))
        assertEquals(asset.url, direct.uri.toString())
    }

    @Test
    fun `请求UA固定为应用名 不带机型与构建号`() {
        // 系统下载器默认 UA 含机型与构建号；显式覆盖后镜像与官方服务器都看不到
        val req = requestOf(downloader.enqueue(asset, "v1.0.0.2"))
        val ua = req.requestHeaders.single { it.first.equals("User-Agent", ignoreCase = true) }.second
        assertEquals("NovaX-Player", ua)
    }

    @Test
    fun `入队前清掉本次落盘残留与旧待装包 其他源的残留不动`() {
        File(dir, "$assetName.s1").writeText("stale-attempt")
        File(dir, assetName).writeText("stale-pending")
        File(dir, "$assetName.s0").writeText("other-attempt")
        downloader.enqueue(asset, "v1.0.0.2", sourceIndex = 1)
        assertFalse("本次落盘残留已删", File(dir, "$assetName.s1").exists())
        assertFalse("旧待装包残留已删", File(dir, assetName).exists())
        assertTrue("其他源的残留留给 cleanup 按策略处理", File(dir, "$assetName.s0").exists())
    }

    // ---------------- 下载完成后的改名归位 ----------------

    @Test
    fun `尝试文件改名归位为资产原名`() {
        val attempt = File(dir, "$assetName.s1").apply { writeText("new") }
        val f = downloader.completedFile(done(attempt), assetName)
        assertTrue("返回原名文件", f != null && f.name == assetName && f.exists())
        assertEquals("new", f!!.readText())
        assertFalse("尝试文件已不存在", attempt.exists())
    }

    @Test
    fun `归位覆盖同名旧待装包`() {
        File(dir, assetName).apply { writeText("old") }
        val attempt = File(dir, "$assetName.s0").apply { writeText("new") }
        val f = downloader.completedFile(done(attempt), assetName)
        assertEquals("new", f!!.readText())
    }

    @Test
    fun `重入 本次文件已归位则直接返回原名文件`() {
        // 进程重启后重入：下载记录仍指向尝试文件，但文件已在上一轮改名归位
        File(dir, assetName).apply { writeText("done") }
        val f = downloader.completedFile(done(File(dir, "$assetName.s2")), assetName)
        assertEquals("done", f!!.readText())
    }

    @Test
    fun `两者皆无返回null`() {
        assertNull(downloader.completedFile(done(File(dir, "$assetName.s0")), assetName))
    }

    @Test
    fun `落盘名本就是资产原名时原样返回`() {
        val same = File(dir, assetName).apply { writeText("legacy") }
        assertEquals("legacy", downloader.completedFile(done(same), assetName)!!.readText())
    }
}
