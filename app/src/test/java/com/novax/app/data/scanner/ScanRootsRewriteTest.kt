package com.novax.app.data.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * T1：scanRoots / excludedDirs JSON 前缀改写测试锚（2026-11-30 设计 §5.2-4-1/2，简报 T1-5）。
 * 覆盖：命中根 / 命中祖先（子根跟随）/ 无命中原样 / DISABLED 透传 / 多根去重 / 删除分支 /
 * excludedDirs 去尾斜杠口径 / 损坏输入原样。
 */
class ScanRootsRewriteTest {

    @Test
    fun `命中根改写为新前缀`() {
        assertEquals(
            """["/store","/photos"]""",
            ScanRoots.rewritePathsInJson("""["/media","/photos"]""", "/media", "/store", isDelete = false),
        )
    }

    @Test
    fun `命中祖先_子根跟随迁移`() {
        assertEquals(
            """["/store/tv","/photos"]""",
            ScanRoots.rewritePathsInJson("""["/media/tv","/photos"]""", "/media", "/store", isDelete = false),
        )
        // fromPath 带尾斜杠（目录条目形态）同判
        assertEquals(
            """["/store/tv"]""",
            ScanRoots.rewritePathsInJson("""["/media/tv"]""", "/media/", "/store", isDelete = false),
        )
    }

    @Test
    fun `命中项与from精确相等_整项替换`() {
        assertEquals(
            """["/store"]""",
            ScanRoots.rewritePathsInJson("""["/media"]""", "/media", "/store", isDelete = false),
        )
    }

    @Test
    fun `toPath带尾斜杠_改写结果无重复分隔符`() {
        assertEquals(
            """["/store/tv"]""",
            ScanRoots.rewritePathsInJson("""["/media/tv"]""", "/media", "/store/", isDelete = false),
        )
    }

    @Test
    fun `段边界敏感_前缀同名兄弟项不误伤`() {
        val json = """["/mediaTV","/media2/x"]"""
        assertEquals(json, ScanRoots.rewritePathsInJson(json, "/media", "/store", isDelete = false))
    }

    @Test
    fun `无命中原样返回_含空白格式不重编码`() {
        val json = """ [ "/photos" , "/x" ] """
        assertEquals(json, ScanRoots.rewritePathsInJson(json, "/media", "/store", isDelete = false))
        assertEquals(json, ScanRoots.rewritePathsInJson(json, "/media", "/store", isDelete = true))
    }

    @Test
    fun `DISABLED哨兵原样透传_不受改写影响`() {
        // from="/" 理论命中一切，但禁用源不参与改写
        assertEquals("[]", ScanRoots.rewritePathsInJson("[]", "/", "/store", isDelete = false))
        assertEquals("[]", ScanRoots.rewritePathsInJson("[]", "/", "/store", isDelete = true))
    }

    @Test
    fun `改写后嵌套项沿用dedup收敛`() {
        // 改写制造出的嵌套项按既有 dedup 规则收敛（外层覆盖内层）
        assertEquals(
            """["/store"]""",
            ScanRoots.rewritePathsInJson("""["/media","/media/tv"]""", "/media", "/store", isDelete = false),
        )
    }

    @Test
    fun `删除分支_命中项移除其余保留`() {
        assertEquals(
            """["/photos"]""",
            ScanRoots.rewritePathsInJson("""["/media","/photos"]""", "/media", "/unused", isDelete = true),
        )
    }

    @Test
    fun `删除分支_全部删除返回null_绝不落DISABLED哨兵`() {
        // scanRoots 空集=列写 null 回退扫根；误写 "[]" 会把已扫描源静默改成仅作文件源
        assertNull(ScanRoots.rewritePathsInJson("""["/media"]""", "/media", "/unused", isDelete = true))
    }

    @Test
    fun `excludedDirs去尾斜杠口径_改写保持目录形态`() {
        assertEquals(
            """["/store/j/junk"]""",
            ScanRoots.rewritePathsInJson("""["/media/junk"]""", "/media", "/store/j", isDelete = false),
        )
        // 旧列残留尾斜杠形态（scanRoots 向导条目自带尾斜杠的亲戚形态）也归一命中，
        // 改写结果不带尾分隔符（excludedDirs 存储口径，FilesViewModel 写侧 trimEnd('/') 同式）
        assertEquals(
            """["/store/j/junk"]""",
            ScanRoots.rewritePathsInJson("""["/media/junk/"]""", "/media", "/store/j", isDelete = false),
        )
        assertNull(ScanRoots.rewritePathsInJson("""["/media/junk"]""", "/media/junk", "/x", isDelete = true))
    }

    @Test
    fun `根整体迁移_所有项跟随`() {
        assertEquals(
            """["/newroot/a","/newroot/b"]""",
            ScanRoots.rewritePathsInJson("""["/a","/b"]""", "/", "/newroot", isDelete = false),
        )
    }

    @Test
    fun `null与损坏JSON原样返回`() {
        assertNull(ScanRoots.rewritePathsInJson(null, "/media", "/store", isDelete = false))
        assertEquals("", ScanRoots.rewritePathsInJson("", "/media", "/store", isDelete = false))
        val broken = """["broken"""
        assertEquals(broken, ScanRoots.rewritePathsInJson(broken, "/media", "/store", isDelete = false))
    }
}
