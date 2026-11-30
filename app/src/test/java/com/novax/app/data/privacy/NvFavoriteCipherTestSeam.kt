package com.novax.app.data.privacy

import java.lang.reflect.Field
import sun.misc.Unsafe

/**
 * Robolectric 测试缝（收藏页与NAS文件管理 T6 壳层用例专用，零生产改动）：
 * Robolectric 无 AndroidKeyStore（仓内既有结论），NvFavoriteDirect 双键查重的 hmac 必抛
 * （NvPrivacyCryptoUnavailableException: AndroidKeyStore not found）→ 整条收藏写链在
 * Robolectric 上恒失败。本缝把 NvFavoriteDirect.CIPHER（Kotlin object → static final 字段，
 * 常规反射 set 被拦）以 Unsafe 静态字段写换入固定密钥软算法，用后 @AfterClass 还原。
 *
 * 密文语义本身由 NvFavoriteDirectTest（JVM fake 注入）覆盖；本缝只为壳层用例解锁全链路。
 */
internal object NvFavoriteCipherTestSeam {

    private val unsafe: Unsafe by lazy {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val field: Field by lazy {
        NvFavoriteDirect::class.java.getDeclaredField("CIPHER").apply { isAccessible = true }
    }

    @Suppress("DEPRECATION")
    private fun put(cipher: NvPrivacyCipher) {
        unsafe.putObject(unsafe.staticFieldBase(field), unsafe.staticFieldOffset(field), cipher)
    }

    /** 换入软算法；返回原值（供还原） */
    fun swapWith(cipher: NvPrivacyCipher): NvPrivacyCipher {
        val original = field.get(NvFavoriteDirect) as NvPrivacyCipher
        put(cipher)
        return original
    }

    /** 还原原始 Keystore 实现（@AfterClass 调用，防跨类污染进程单例） */
    fun restore(original: NvPrivacyCipher) {
        put(original)
    }
}
