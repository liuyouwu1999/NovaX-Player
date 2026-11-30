package com.novax.app.data.webdav

import com.novax.app.data.db.SourceEntity
import com.novax.app.data.db.SourceType
import com.novax.app.data.fileops.NvFileOpsPolicy
import com.novax.app.data.fileops.NvWriteErrors
import com.novax.app.data.fileops.NvFileOpsPolicy.WriteErrorKind
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T2 WebDAV 写方法（delete/rename/mkdir）wire 级单测（2026-11-30 设计 §5.1，mockwebserver3）：
 * 请求头断言（Overwrite: F 恒带 / Destination 值 / DELETE·MOVE·MKCOL 方法 / Basic 认证头）
 * 与 403/412/405 响应 → 结构化状态码（WebDavStatusException.cause 链）→
 * NvFileOpsPolicy.classifyWriteFailure 分类的全链管线。
 *
 * 覆盖不到的挂账 T8 冒烟：真实 NAS 服务器行为（Digest 401 挑战下的 MOVE/MKCOL、
 * 集合删除递归、目标存在时各服务器 412/405 实际回码差异）。
 */
class WebDavClientWriteTest {

    private lateinit var server: MockWebServer
    private lateinit var client: WebDavClient

    /** 远端模拟样本：/dav 根路径 + 无真实语义的本地凭据（mock 服务器不校验） */
    private fun source(port: Int = server.port) = SourceEntity(
        type = SourceType.WEBDAV, nickname = "w", host = "127.0.0.1", port = port,
        username = "u", password = "p", shareOrPath = "/dav",
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = WebDavClient(httpClient = okhttp3.OkHttpClient())
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun enqueue(code: Int) {
        server.enqueue(MockResponse(code = code))
    }

    // ---------- DELETE ----------

    @Test
    fun delete_file_sendsDeleteMethod_withoutTrailingSlash() = runBlocking {
        enqueue(204)
        val result = client.delete(source(), "/media/a.mkv")
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/dav/media/a.mkv", req.target)

    }

    @Test
    fun delete_dir_keepsTrailingSlash_sameHttpMethod() = runBlocking {
        enqueue(204)
        val result = client.delete(source(), "/media/")
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)   // 文件/目录同一 DELETE 方法（服务器递归删集合）
        assertEquals("/dav/media/", req.target)

    }

    @Test
    fun delete_403_causeChainCarriesHttpCode_forPermissionClassification() = runBlocking {
        enqueue(403)
        val result = client.delete(source(), "/a.mkv")
        assertTrue(result.isFailure)
        val structured = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
        assertEquals(403, structured.httpCode)
        assertEquals(
            WriteErrorKind.PERMISSION_DENIED,
            NvFileOpsPolicy.classifyWriteFailure(structured.smbStatus, structured.sftpStatus, structured.httpCode),
        )

    }

    // ---------- MOVE / rename ----------

    @Test
    fun rename_sendsMoveWithOverwriteF_andDestinationUrl() = runBlocking {
        enqueue(201)
        val result = client.rename(source(), "/movies/a.mkv", "/movies/b.mkv")
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("MOVE", req.method)
        // 防覆盖红线：Overwrite: F 恒带（RFC 4918 默认 T 是静默覆盖，漏发即事故）
        assertEquals("F", req.headers["Overwrite"])
        assertEquals(
            "http://127.0.0.1:${server.port}/dav/movies/b.mkv",
            req.headers["Destination"],
        )
        assertEquals("/dav/movies/a.mkv", req.target)
        // Basic 预置认证随写请求挂载（复用既有 authOf）
        assertTrue((req.headers["Authorization"] ?: "").startsWith("Basic "))

    }

    @Test
    fun rename_dirTargetAndSource_carryTrailingSlashForms() = runBlocking {
        enqueue(201)
        val result = client.rename(source(), "/movies/", "/store/")
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("/dav/movies/", req.target)
        assertEquals("http://127.0.0.1:${server.port}/dav/store/", req.headers["Destination"])

    }

    @Test
    fun rename_412_mapsToNameCollision_viaCauseChain() = runBlocking {
        enqueue(412)
        val result = client.rename(source(), "/a.mkv", "/b.mkv")
        assertTrue(result.isFailure)
        val structured = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
        assertEquals(412, structured.httpCode)
        assertEquals(
            WriteErrorKind.NAME_COLLISION,
            NvFileOpsPolicy.classifyWriteFailure(structured.smbStatus, structured.sftpStatus, structured.httpCode),
        )

    }

    @Test
    fun rename_403_mapsToPermissionDenied_viaCauseChain() = runBlocking {
        enqueue(403)
        val result = client.rename(source(), "/a.mkv", "/b.mkv")
        assertTrue(result.isFailure)
        val structured = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
        assertEquals(
            WriteErrorKind.PERMISSION_DENIED,
            NvFileOpsPolicy.classifyWriteFailure(structured.smbStatus, structured.sftpStatus, structured.httpCode),
        )

    }

    @Test
    fun rename_500_mapsToGeneric_viaCauseChain() = runBlocking {
        enqueue(500)
        val result = client.rename(source(), "/a.mkv", "/b.mkv")
        assertTrue(result.isFailure)
        val structured = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
        assertEquals(
            WriteErrorKind.GENERIC,
            NvFileOpsPolicy.classifyWriteFailure(structured.smbStatus, structured.sftpStatus, structured.httpCode),
        )

    }

    // ---------- MKCOL / mkdir ----------

    @Test
    fun mkdir_sendsMkcolMethod_withCollectionUrlForm() = runBlocking {
        enqueue(201)
        val result = client.mkdir(source(), "/newdir")
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("MKCOL", req.method)
        assertEquals("/dav/newdir/", req.target)

    }

    @Test
    fun mkdir_405_mapsToNameCollision_viaCauseChain() = runBlocking {
        // MKCOL 撞已存在集合回 405（非 412）——同名拒绝分类
        enqueue(405)
        val result = client.mkdir(source(), "/existing")
        assertTrue(result.isFailure)
        val structured = NvWriteErrors.structuredOf(result.exceptionOrNull()!!)
        assertEquals(
            WriteErrorKind.NAME_COLLISION,
            NvFileOpsPolicy.classifyWriteFailure(structured.smbStatus, structured.sftpStatus, structured.httpCode),
        )

    }

    // ---------- 结构化载体本身 ----------

    @Test
    fun statusException_codeExposed_causeNull() {
        // 结构化载体约定：HTTP 码随异常携带（IOException 子类），cause 可空
        val ex = WebDavStatusException(412, "WebDAV MOVE failed: HTTP 412")
        assertEquals(412, ex.httpCode)
        assertNull(ex.cause)
    }
}
