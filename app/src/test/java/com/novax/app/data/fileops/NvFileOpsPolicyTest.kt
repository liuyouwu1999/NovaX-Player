package com.novax.app.data.fileops

import com.hierynomus.mserref.NtStatus
import com.novax.app.data.fileops.NvFileOpsPolicy.WriteErrorKind.GENERIC
import com.novax.app.data.fileops.NvFileOpsPolicy.WriteErrorKind.NAME_COLLISION
import com.novax.app.data.fileops.NvFileOpsPolicy.WriteErrorKind.PERMISSION_DENIED
import com.novax.app.player.SOFT_ROUTE_KEY_PREFIX
import net.schmizz.sshj.sftp.Response.StatusCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1 纯函数策略层测试锚（2026-11-30 设计 §5.1/§5.2/§5.3，简报 T1）：
 * 错误分类三协议全状态码表 / move 推导 / SMB 同共享与虚拟根禁写 / 防环 / 软解路由键重建。
 */
class NvFileOpsPolicyTest {

    // ---------- 错误分类：SMB ----------

    @Test
    fun `smb常量与smbj_NtStatus枚举值锚定_防漂移`() {
        assertEquals(0xC0000022L, NtStatus.STATUS_ACCESS_DENIED.getValue())
        // 简报原文 0xC0000047 系笔误：smbj 0.14.0 NtStatus 字节码与 MS [MS-ERREF] 均为
        // 0xC0000035（OBJECT_NAME_NOT_FOUND=0xC0000034 相邻同族），以依赖字节码为准
        assertEquals(0xC0000035L, NtStatus.STATUS_OBJECT_NAME_COLLISION.getValue())
        assertEquals(NtStatus.STATUS_ACCESS_DENIED.getValue(), NvFileOpsPolicy.SMB_STATUS_ACCESS_DENIED)
        assertEquals(
            NtStatus.STATUS_OBJECT_NAME_COLLISION.getValue(),
            NvFileOpsPolicy.SMB_STATUS_OBJECT_NAME_COLLISION,
        )
    }

    @Test
    fun `smb_访问拒绝与同名碰撞映射`() {
        assertEquals(PERMISSION_DENIED, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC0000022L, sftpStatus = null, httpCode = null))
        assertEquals(NAME_COLLISION, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC0000035L, sftpStatus = null, httpCode = null))
    }

    @Test
    fun `smb_其他NTSTATUS走GENERIC`() {
        // OBJECT_NAME_NOT_FOUND(0xC0000034) / INVALID_PARAMETER(0xC000000D) 等无专属文案语义
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC0000034L, sftpStatus = null, httpCode = null))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC000000DL, sftpStatus = null, httpCode = null))
    }

    @Test
    fun `smb_DOS兼容形态0x5按访问拒绝处理`() {
        // 老 NAS / SMB1 错误风格的 ERROR_ACCESS_DENIED(5)（见常量 kdoc 依据）
        assertEquals(PERMISSION_DENIED, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0x5L, sftpStatus = null, httpCode = null))
    }

    // ---------- 错误分类：SFTP ----------

    @Test
    fun `sftp_权限拒绝映射PERMISSION_DENIED`() {
        assertEquals(PERMISSION_DENIED, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = StatusCode.PERMISSION_DENIED, httpCode = null))
    }

    @Test
    fun `sftp_显式已存在映射同名`() {
        assertEquals(NAME_COLLISION, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = StatusCode.FILE_ALREADY_EXISTS, httpCode = null))
    }

    @Test
    fun `sftp_FAILURE保持GENERIC_同名由预检拦截`() {
        // OpenSSH 裸 rename 撞已存在目标回 FAILURE（设计 §5.1）——分类器不猜测性升格：
        // 同名主拦截在调用侧 statExistence 预检，FAILURE 归通用文案。
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = StatusCode.FAILURE, httpCode = null))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = StatusCode.NO_SUCH_FILE, httpCode = null))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = StatusCode.WRITE_PROTECT, httpCode = null))
    }

    // ---------- 错误分类：WebDAV ----------

    @Test
    fun `webdav_403权限_412与405同名`() {
        assertEquals(PERMISSION_DENIED, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 403))
        assertEquals(NAME_COLLISION, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 412))
        assertEquals(NAME_COLLISION, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 405))
    }

    @Test
    fun `webdav_其余HTTP码走GENERIC`() {
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 404))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 409))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 500))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = 200))
    }

    // ---------- 错误分类：调用约定外输入（定死约定） ----------

    @Test
    fun `约定外输入_全空与多路同传一律GENERIC_分类器不抛异常`() {
        // 调用约定=恰一路非空；约定外保守回 GENERIC（kdoc 已注明），永不成崩溃点
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = null, httpCode = null))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC0000022L, sftpStatus = StatusCode.PERMISSION_DENIED, httpCode = null))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC0000022L, sftpStatus = null, httpCode = 403))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = null, sftpStatus = StatusCode.PERMISSION_DENIED, httpCode = 403))
        assertEquals(GENERIC, NvFileOpsPolicy.classifyWriteFailure(smbStatus = 0xC0000022L, sftpStatus = StatusCode.PERMISSION_DENIED, httpCode = 403))
    }

    // ---------- move 目标推导 ----------

    @Test
    fun `move推导_普通名与目录尾斜杠两形态`() {
        assertEquals("/media/a.mkv", NvFileOpsPolicy.moveTargetPath("/media", "a.mkv"))
        assertEquals("/media/a.mkv", NvFileOpsPolicy.moveTargetPath("/media/", "a.mkv"))
        assertEquals("/a.mkv", NvFileOpsPolicy.moveTargetPath("", "a.mkv"))
    }

    @Test
    fun `move推导_中文名与多级目录`() {
        assertEquals("/电影/合集/电影.mp4", NvFileOpsPolicy.moveTargetPath("/电影/合集", "电影.mp4"))
        assertEquals("/电影/合集/电影.mp4", NvFileOpsPolicy.moveTargetPath("/电影/合集/", "电影.mp4"))
    }

    @Test
    fun `move推导_脏目录分隔符先归一`() {
        assertEquals("/media/sub/a.mkv", NvFileOpsPolicy.moveTargetPath("/media//sub/", "a.mkv"))
    }

    @Test
    fun `move推导_空名回落目录自身_由调用侧同名与防环兜底`() {
        // NvPaths.join 既有语义（kdoc 已注明）：空名/"."/".." 返回 normalize(dir)——
        // 目标==来源，同名拒绝/防环判定兜底，推导层不做猜测性校验
        assertEquals("/media", NvFileOpsPolicy.moveTargetPath("/media", ""))
        assertEquals("/media", NvFileOpsPolicy.moveTargetPath("/media", ".."))
    }

    // ---------- SMB 可写门控 / 同共享判定 ----------

    @Test
    fun `smb_blank共享整源禁写`() {
        assertFalse(NvFileOpsPolicy.isWritableSmbPath(null, "/a/b.mkv"))
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("", "/a/b.mkv"))
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("   ", "/a/b.mkv"))
        assertFalse(NvFileOpsPolicy.sameSmbShare(null, "/anywhere"))
        assertFalse(NvFileOpsPolicy.sameSmbShare("", "/anywhere"))
    }

    @Test
    fun `smb_已配共享的普通路径可写`() {
        assertTrue(NvFileOpsPolicy.isWritableSmbPath("media", "/a/b.mkv"))
        assertTrue(NvFileOpsPolicy.isWritableSmbPath("media", "/"))
    }

    @Test
    fun `smb_虚拟前缀路径fail_closed禁写`() {
        // 配置了共享的客户端拿 /@share 虚拟路径写盘会在共享里字面建 "@share" 目录
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("media", "/@share/Media/a.mkv"))
    }

    @Test
    fun `smb_裸虚拟根前缀拒绝_无共享名形态fail_closed`() {
        // T1 复审移交 T2 的顺手加固：shareNameOf 对裸 "/@share"（无尾斜杠/共享名）返 null
        // 会被误判成「普通共享内路径」放行——精确相等先行拒绝，fail-closed
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("media", "/@share"))
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("media", "/@share/"))
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("media", "//@share"))
        assertFalse(NvFileOpsPolicy.isWritableSmbPath("media", "/@share//"))
    }

    @Test
    fun `smb同共享_普通路径恒真_虚拟根大小写命中`() {
        // 配置共享源的正常浏览形态：目标与来源同源即同共享（含根 "/"）
        assertTrue(NvFileOpsPolicy.sameSmbShare("media", "/movies"))
        assertTrue(NvFileOpsPolicy.sameSmbShare("media", "/"))
        // 虚拟根形态：共享名解析 + ignoreCase（Windows/Samba 不分大小写）
        assertTrue(NvFileOpsPolicy.sameSmbShare("Media", "/@share/media/sub"))
        assertTrue(NvFileOpsPolicy.sameSmbShare("media", "/@share/MEDIA"))
        // 跨共享
        assertFalse(NvFileOpsPolicy.sameSmbShare("media", "/@share/Movies/x"))
    }

    @Test
    fun `smb同共享_配置共享名提取镜像createEntry口径`() {
        // SmbClient.createEntry：shareName = shareOrPath.trim().trimStart('/')
        assertTrue(NvFileOpsPolicy.sameSmbShare("/media", "/@share/media/x"))
        assertTrue(NvFileOpsPolicy.sameSmbShare(" media ", "/movies"))
    }

    // ---------- 防环判定 ----------

    @Test
    fun `防环_精确相等拒绝_含尾斜杠形态`() {
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/a/b", "/a/b"))
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/a/b", "/a/b/"))
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/a/b/", "/a/b"))
    }

    @Test
    fun `防环_移入自身子树拒绝`() {
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/a", "/a/b"))
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/a", "/a/b/c"))
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/a", "/a/b//c"))
        // 关键参数序锚：目标在来源之内（简报原文参数序与此相反，按 NvPaths.isChildOf
        // 既有签名修正——本用例即防「参数序写反」的回归护栏）
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/movies", "/movies/collections"))
    }

    @Test
    fun `防环_无关与兄弟目录合法`() {
        assertFalse(NvFileOpsPolicy.isMoveIntoSelf("/a", "/x/y"))
        assertFalse(NvFileOpsPolicy.isMoveIntoSelf("/a/b", "/a/c"))
        assertFalse(NvFileOpsPolicy.isMoveIntoSelf("/a/b", "/a2/b"))
    }

    @Test
    fun `防环_段边界敏感_前缀同名的兄弟目录不误伤`() {
        assertFalse(NvFileOpsPolicy.isMoveIntoSelf("/media", "/mediaTV"))
    }

    @Test
    fun `防环_移到源根合法_移根目录自身拒绝`() {
        assertFalse(NvFileOpsPolicy.isMoveIntoSelf("/a/b", "/"))
        // 根目录是移动目标时目标必在根之内 → 拒（根不可被移动）
        assertTrue(NvFileOpsPolicy.isMoveIntoSelf("/", "/a"))
    }

    @Test
    fun `防环_文件移回父目录不判环_同名拒绝兜底`() {
        // 目标==原路径的场景归同名拒绝红线管，防环不越权
        assertFalse(NvFileOpsPolicy.isMoveIntoSelf("/x/a.mkv", "/x"))
    }

    // ---------- 软解路由键重建 ----------

    @Test
    fun `键构造_NAS已编码段与LOCAL绝对路径两形态`() {
        // NAS：novax://<id> + 已 encode 段（中文/空格已编码，encode 组装在调用侧）
        assertEquals(
            "novax://1/media/%E7%94%B5%E5%BD%B1/a.mkv",
            NvFileOpsPolicy.novaxUrlBody(1L, "/media/%E7%94%B5%E5%BD%B1/a.mkv"),
        )
        assertEquals(
            "novax_softroute_novax://3/docs/my%20file.mkv",
            NvFileOpsPolicy.softRouteKeyOf("novax://3/docs/my%20file.mkv"),
        )
        // LOCAL：绝对路径原串不编码（PlayerActivity SOFT_ROUTE_KEY_PREFIX + p.url 同式）
        assertEquals(
            "novax_softroute_/sdcard/Movies/电影 a.mkv",
            NvFileOpsPolicy.softRouteKeyOf("/sdcard/Movies/电影 a.mkv"),
        )
        // 前缀字面锚定（单一权威在 player.SOFT_ROUTE_KEY_PREFIX，此处防策略层误拷贝）
        assertEquals("novax_softroute_", SOFT_ROUTE_KEY_PREFIX)
    }

    @Test
    fun `键重建_NAS与LOCAL产出新旧键对`() {
        val (oldKey, newKey) = NvFileOpsPolicy.planSoftRouteKeyRename(
            "novax://1/media/%E6%97%A7.mkv",
            "novax://1/store/%E6%96%B0.mkv",
        )!!
        assertEquals("novax_softroute_novax://1/media/%E6%97%A7.mkv", oldKey)
        assertEquals("novax_softroute_novax://1/store/%E6%96%B0.mkv", newKey)

        val (oldLocal, newLocal) = NvFileOpsPolicy.planSoftRouteKeyRename(
            "/sdcard/Movies/a b/电影.mkv",
            "/sdcard/Movies/x/电影.mkv",
        )!!
        assertEquals("novax_softroute_/sdcard/Movies/a b/电影.mkv", oldLocal)
        assertEquals("novax_softroute_/sdcard/Movies/x/电影.mkv", newLocal)
    }

    @Test
    fun `键重建_地址未变化返回null无需迁移`() {
        assertNull(NvFileOpsPolicy.planSoftRouteKeyRename("novax://1/media/a.mkv", "novax://1/media/a.mkv"))
        assertNull(NvFileOpsPolicy.planSoftRouteKeyRename("/sdcard/a.mkv", "/sdcard/a.mkv"))
    }
}
