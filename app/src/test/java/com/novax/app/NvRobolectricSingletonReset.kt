package com.novax.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.lang.reflect.Field
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel

/**
 * Robolectric 测试沙箱复位辅助（收藏页与NAS文件管理 T7）：同配置（同 @Config sdk）的测试
 * 共享同一 sandbox classloader——进程级单例（MediaDb / NvPrivacyAccess）跨测试方法存活，
 * 前序用例的库行会污染后序用例（Robolectric 每 method 独立 dataDir，但静态 instance 仍指
 * 旧 method 的库文件 = 行残留根因；Windows 文件锁与 exact-count 断言一并受害）。
 *
 * 复位三步：①NvPrivacyAccess 静态 instance 置空前 cancel 其常驻观察 scope（防 close 后
 * 协程抛 closed-db 未处理异常）；②MediaDb 静态 instance close + 置空；③删旧实例路径的
 * 库文件。注意 Kotlin companion @Volatile var 编译为**外层类的 static 字段**（javap 实证：
 * `private static volatile MediaDb instance` 挂在 MediaDb 上而非 Companion），故反射拿
 * static 字段、holder 传 null。仓内既有 seam（NvFavoriteCipherTestSeam）同思路。
 */
internal object NvRobolectricSingletonReset {

    /** static 字段读写（Kotlin companion var 编译形态：外层类 static 字段） */
    private fun staticField(className: String, name: String): Pair<Field, Any?> {
        val f = Class.forName(className).getDeclaredField(name)
        f.isAccessible = true
        return Pair(f, f.get(null))
    }

    fun resetDbAndPrivacy() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        // ①NvPrivacyAccess：cancel 常驻观察 scope（其构造 MainScope 收集 privacy_rules 流）+ 置空
        runCatching {
            val (f, old) = staticField("com.novax.app.data.privacy.NvPrivacyAccess", "instance")
            if (old != null) {
                runCatching {
                    val scopeF = old.javaClass.getDeclaredField("scope")
                    scopeF.isAccessible = true
                    val scope = scopeF.get(old) as? CoroutineScope
                    if (scope != null) scope.cancel()
                }
                f.set(null, null)
            }
            Unit
        }
        // ②MediaDb：close 旧连接（释放文件锁）+ 静态 instance 置空（用例内首次 get 重建）
        runCatching {
            val (f, old) = staticField("com.novax.app.data.db.MediaDb", "instance")
            if (old is androidx.room.RoomDatabase) {
                runCatching { old.close() }
            }
            f.set(null, null)
            Unit
        }
        // ③库文件删除（连接已断；新用例首次 get 在其独立 dataDir 重建空库）
        runCatching {
            listOf("", "-wal", "-shm").forEach { suffix ->
                app.getDatabasePath("novax_media.db" + suffix).delete()
            }
            Unit
        }
    }
}
