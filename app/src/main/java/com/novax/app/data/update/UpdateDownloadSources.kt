package com.novax.app.data.update

/**
 * 更新包下载源级联（spec 2026-11-24 §4.1）：顺序 = 优先级，镜像在前、官方直连殿后。
 * 源 = URL 前缀：空串=直连（资产官方地址原样）；非空 = `https://<镜像>/https://github.com/...`。
 * 用户零选择的自动级联（先例见 spec）。改动名单须同步修订隐私政策 policy_p3_p6（五语言）。
 */
object UpdateDownloadSources {

    val DEFAULT: List<String> = listOf("https://gh-proxy.com", "https://ghfast.top", "")

    private const val GITHUB_HTTPS_PREFIX = "https://github.com/"

    /** 源前缀归一：空=直连；去尾斜杠后补一个 / */
    fun normalize(source: String): String =
        source.trim().let { if (it.isEmpty()) "" else it.trimEnd('/') + "/" }

    /**
     * 实际下载地址。镜像只包装 GitHub 官方资产地址——其余地址（契约漂移）一律直连，
     * 不把非 GitHub 地址外送给第三方镜像。
     */
    fun urlFor(source: String, officialUrl: String): String {
        if (!isMirrorable(officialUrl)) return officialUrl
        return normalize(source) + officialUrl
    }

    /** 该资产地址适用的级联：GitHub 官方地址 → [sources]；其余 → 仅直连 */
    fun forUrl(officialUrl: String, sources: List<String> = DEFAULT): List<String> =
        if (isMirrorable(officialUrl)) sources.ifEmpty { listOf("") } else listOf("")

    private fun isMirrorable(officialUrl: String): Boolean = officialUrl.startsWith(GITHUB_HTTPS_PREFIX)

    /** 单次下载尝试的落盘名：各源互异（spec §4.3——同名会被上一源的收尾清理误删） */
    fun attemptFileName(assetName: String, sourceIndex: Int): String = "$assetName.s$sourceIndex"
}
