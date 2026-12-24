package com.novax.app.data.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 崩溃日志解析用例（2026-12-24「导出诊断日志」红线段）：NvCrashLog 文件格式 =
 * 头部 key=value + 空行 + 堆栈。导出只允许异常类名 + 时间——message/堆栈可能带
 * URL / 文件路径（落盘前虽过通用掩码，解析层只取类名，双保险），本类逐例断言。
 */
class NvDiagCrashParseTest {

    @Test
    fun `标准崩溃文件只提取类名和时间`() {
        val text = listOf(
            "source=appIoScope",
            "time=2026-12-23 21:08:44",
            "thread=main",
            "app=NovaX debug",
            "",
            "java.lang.RuntimeException: SECRET-MSG http://192.168.1.50:5005/dav /private/movies/a.mp4",
            "\tat com.example.Foo.bar(Foo.java:12)",
            "\tat com.example.Bar.baz(Bar.java:3)",
            "Caused by: java.lang.IllegalStateException: ALSO-SECRET-MSG",
            "\tat com.example.Foo.inner(Foo.java:9)",
        ).joinToString("\n")
        val crash = NvDiagCrashParse.parse(text)!!
        assertEquals("java.lang.RuntimeException", crash.exceptionClass)
        assertEquals("2026-12-23 21:08:44", crash.time)
        // 导出文本最终形态也不含 message 标记
        val report = NvDiagReport.build(NoCrashSnapshot.snapshotWithCrash(crash))
        assertEquals(
            // substringAfter 已吃掉 [last_crash] 标题行本身，期望值从 time= 行起
            "time=2026-12-23 21:08:44\nexception=java.lang.RuntimeException\n",
            report.substringAfter("[last_crash]\n"),
        )
        for (marker in listOf("SECRET-MSG", "ALSO-SECRET-MSG", "192.168.1.50", "/private/movies", "at com.example")) {
            assertTrue("导出不应含标记：$marker", !report.contains(marker))
        }
    }

    @Test
    fun `时间行缺失时返回空时间由采集端回退文件时间`() {
        val text = listOf(
            "thread=main",
            "",
            "java.lang.OutOfMemoryError: SECRET-HEAP",
            "\tat com.example.Foo.bar(Foo.java:1)",
        ).joinToString("\n")
        val crash = NvDiagCrashParse.parse(text)!!
        assertEquals("java.lang.OutOfMemoryError", crash.exceptionClass)
        assertNull(crash.time)
    }

    @Test
    fun `message被掩码改写后类名仍可读`() {
        // NvCrashLog 落盘前把 message 里的 URL/路径掩成 ***；类名不受影响
        val text = listOf(
            "time=2026-12-23 21:08:44",
            "",
            "java.io.IOException: ***",
            "\tat com.example.Foo.bar(Foo.java:1)",
        ).joinToString("\n")
        val crash = NvDiagCrashParse.parse(text)!!
        assertEquals("java.io.IOException", crash.exceptionClass)
        assertEquals("2026-12-23 21:08:44", crash.time)
    }

    @Test
    fun `非类名首行fail_closed为unparsed不透出原行`() {
        val text = listOf(
            "time=2026-12-23 21:08:44",
            "",
            "一段不像类名的怪行 SECRET-WEIRD extra words",
            "\tat com.example.Foo.bar(Foo.java:1)",
        ).joinToString("\n")
        val crash = NvDiagCrashParse.parse(text)!!
        assertEquals(NvDiagCrashParse.UNPARSED, crash.exceptionClass)
        assertEquals("2026-12-23 21:08:44", crash.time)
    }

    @Test
    fun `异常行缺失只有帧行时返回null`() {
        val text = listOf(
            "time=2026-12-23 21:08:44",
            "",
            "\tat com.example.Foo.bar(Foo.java:1)",
            "\tat com.example.Bar.baz(Bar.java:2)",
        ).joinToString("\n")
        assertNull(NvDiagCrashParse.parse(text))
    }

    @Test
    fun `空文本返回null`() {
        assertNull(NvDiagCrashParse.parse(""))
        assertNull(NvDiagCrashParse.parse("\n\n"))
    }

    /** 最小快照桥（把解析结果送进报告层看最终文本） */
    private object NoCrashSnapshot {
        fun snapshotWithCrash(crash: NvDiagLastCrash?) = NvDiagSnapshot(
            generatedAtMs = 0L,
            versionName = "1.0.0.0",
            versionCode = 1L,
            applicationId = "com.novax.app",
            debugBuild = true,
            deviceModel = "Example",
            androidRelease = "14",
            sdkInt = 34,
            settings = emptyList(),
            sourceCounts = emptyMap(),
            mediaItemCount = 0,
            historyCount = 0,
            favoriteCount = 0,
            thumbCacheFiles = 0,
            cacheBytes = 0L,
            lastCrash = crash,
        )
    }
}
