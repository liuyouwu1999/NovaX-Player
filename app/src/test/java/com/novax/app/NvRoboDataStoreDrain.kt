package com.novax.app

import android.content.Context
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.novax.app.player.playerPrefsStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows

/**
 * Robolectric 用例收尾时排空 DataStore：跑一遍主线程消息队列，再等一次空写入完成；排不空就再来，
 * 超时返回 false。会驱动真实 ViewModel 写 [novaxUiPrefs] / [playerPrefsStore]、而且 Main 还是 Robolectric
 * 主线程的 Robolectric 用例类，要在 `@After` 里调一次。Main 已经用 UnconfinedTestDispatcher 换掉的类不用调，
 * 那种类里的写入不会排到主线程。
 *
 * 为什么需要（2026-12-08 最小实验证实，此前只当「DataStore 偶发楔死」经验性缓解）：
 * DataStore 1.1.7 写入时把「算新值」这一步放回调用方的协程上下文里执行
 * （DataStoreImpl.transformAndWrite → withContext(callerContext)）。调用方是 viewModelScope
 * （Dispatchers.Main.immediate）时——比如 FilesViewModel.persistLastDir 记住上次浏览目录的那个
 * 发了不等结果的写入——这一步会 post 到主线程消息队列。Robolectric 的主 Looper 默认是 PAUSED 模式，队列
 * 不会自己跑；用例一结束环境重置，排着的那一步被丢掉，DataStore 的消费者协程就持着内部锁一直挂着：本进程里
 * 这个 DataStore 之后的所有写入都不返回。这两个 DataStore 都是进程级单例，后面的
 * UpdateViewModelStateMachineTest 会整类超时。
 *
 * 只调 idle() 不够：transform 可能还没 post 出来（IO 线程还在读盘），所以要「跑队列 + 等空写入」交替做，
 * 直到一次空写入真的完成。
 *
 * 排空期间主线程队列里排着的 runnable 都会被执行，其中抛出的异常会直接从这里抛出去（用例失败，便于定位），
 * 不走「返回 false」那条路。
 */
object NvRoboDataStoreDrain {
    fun drain(context: Context, timeoutMs: Long = 10_000): Boolean {
        val stores: List<DataStore<Preferences>> = listOf(context.novaxUiPrefs, context.playerPrefsStore)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val drained = runCatching {
                runBlocking { stores.forEach { withTimeout(1_000) { it.edit { } } } }
            }.isSuccess
            if (drained) return true
            if (System.currentTimeMillis() >= deadline) return false
        }
    }
}
