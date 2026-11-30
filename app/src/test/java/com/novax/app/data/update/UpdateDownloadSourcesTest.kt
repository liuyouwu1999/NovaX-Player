package com.novax.app.data.update

import org.junit.Assert.assertEquals
import org.junit.Test

private const val OFFICIAL =
    "https://github.com/example/player/releases/download/v1.0.0.24/NovaX-1.0.0.24-arm64-v8a.apk"

/** 下载源级联（spec 2026-11-24 §4.1）：源顺序防呆 / 前缀归一 / 地址构造（镜像只包装 GitHub 官方地址）/ 落盘名互异 */
class UpdateDownloadSourcesTest {

    @Test fun `默认级联顺序 镜像在前 官方直连殿后`() {
        // 防呆：默认源必须是「gh-proxy.com、ghfast.top、直连」的顺序（项目所有者实测 gh-proxy 最快）
        assertEquals(listOf("https://gh-proxy.com", "https://ghfast.top", ""), UpdateDownloadSources.DEFAULT)
    }

    @Test fun `前缀归一 空为直连 去尾斜杠补一`() {
        assertEquals("", UpdateDownloadSources.normalize(""))
        assertEquals("", UpdateDownloadSources.normalize("  "))
        assertEquals("https://ghfast.top/", UpdateDownloadSources.normalize("https://ghfast.top"))
        assertEquals("https://ghfast.top/", UpdateDownloadSources.normalize("https://ghfast.top/"))
    }

    @Test fun `地址构造 直连原样 镜像为前缀加官方地址`() {
        assertEquals(OFFICIAL, UpdateDownloadSources.urlFor("", OFFICIAL))
        assertEquals("https://gh-proxy.com/$OFFICIAL", UpdateDownloadSources.urlFor("https://gh-proxy.com", OFFICIAL))
        assertEquals("https://ghfast.top/$OFFICIAL", UpdateDownloadSources.urlFor("https://ghfast.top/", OFFICIAL))
    }

    @Test fun `GitHub官方地址的级联等于默认源表`() {
        assertEquals(UpdateDownloadSources.DEFAULT, UpdateDownloadSources.forUrl(OFFICIAL))
    }

    @Test fun `非GitHub官方地址不外送镜像 整条级联退化为仅直连`() {
        val other = "https://example.com/NovaX-1.0.0.24-arm64-v8a.apk"
        assertEquals(other, UpdateDownloadSources.urlFor("https://gh-proxy.com", other))
        assertEquals(listOf(""), UpdateDownloadSources.forUrl(other))
        // 明文 http 同属「非 https://github.com/」：不套镜像
        assertEquals("http://github.com/x.apk", UpdateDownloadSources.urlFor("https://gh-proxy.com", "http://github.com/x.apk"))
    }

    @Test fun `落盘名按源下标互异`() {
        assertEquals("NovaX-1.0.0.24-arm64-v8a.apk.s0", UpdateDownloadSources.attemptFileName("NovaX-1.0.0.24-arm64-v8a.apk", 0))
        assertEquals("NovaX-1.0.0.24-arm64-v8a.apk.s2", UpdateDownloadSources.attemptFileName("NovaX-1.0.0.24-arm64-v8a.apk", 2))
    }
}
