package com.novax.app

import android.content.Context
import android.util.Log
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
 * 协程抛 closed-db 未处理异常；scope 已在收口侧字段化——T7 复审 P2-1，纯构造参数形态
 * 反射取不到）；②MediaDb 静态 instance close + 置空；③删旧实例路径的库文件。
 * 注意 Kotlin companion @Volatile var 编译为**外层类的 static 字段**（javap 实证：
 * `private static volatile MediaDb instance` 挂在 MediaDb 上而非 Companion），故反射拿
 * static 字段、holder 传 null。仓内既有 seam（NvFavoriteCipherTestSeam）同思路。
 *
 * 失效必响（T7 复审 P2-2）：各步反射失败/字段缺失不再静默——复位 no-op = 静态单例跨用例
 * 残留无声复发（正是本缝要治的病），必须打日志让失效可定位。字段改名/换库名时在此处爆。
 */
internal object NvRobolectricSingletonReset {

    private const val TAG = "NvRoboReset"
    private const val DB_NAME = "novax_media.db"

    /** static 字段读写（Kotlin companion var 编译形态：外层类 static 字段）；失败打日志并抛出 */
    private fun staticField(className: String, name: String): Pair<Field, Any?> {
        try {
            val f = Class.forName(className).getDeclaredField(name)
            f.isAccessible = true
            return Pair(f, f.get(null))
        } catch (t: Throwable) {
            Log.w(TAG, "reset seam broke: $className.$name missing — fix the seam, not silently skip")
            throw t
        }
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
                    check(scope != null) { "NvPrivacyAccess.scope is not a CoroutineScope" }
                    scope.cancel()
                }.onFailure { t ->
                    Log.w(TAG, "privacy scope cancel failed: ${t.message}")
                }
                f.set(null, null)
            }
            Unit
        }.onFailure { t -> Log.w(TAG, "privacy instance reset failed: ${t.message}") }
        // ②MediaDb：close 旧连接（释放文件锁）+ 静态 instance 置空（用例内首次 get 重建）
        runCatching {
            val (f, old) = staticField("com.novax.app.data.db.MediaDb", "instance")
            if (old is androidx.room.RoomDatabase) {
                runCatching { old.close() }.onFailure { t ->
                    Log.w(TAG, "media db close failed: ${t.message}")
                }
            }
            f.set(null, null)
            Unit
        }.onFailure { t -> Log.w(TAG, "media db instance reset failed: ${t.message}") }
        // ③库文件删除（连接已断；新用例首次 get 在其独立 dataDir 重建空库）
        runCatching {
            listOf("", "-wal", "-shm").forEach { suffix ->
                app.getDatabasePath(DB_NAME + suffix).delete()
            }
            Unit
        }
    }
}
