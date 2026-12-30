package com.novax.app.player

/**
 * 「网络是否真的恢复过」的纯逻辑（2026-12-30，独立复审 P1-1）。
 *
 * 背景：`ConnectivityManager.registerNetworkCallback` 注册时会**立刻**把当前已经连着的网络
 * 回调一遍 `onAvailable`。旧代码把这一次回调当成「网络恢复」，错误层每弹一次就立即自动重试
 * ——遇到重试必败的文件（截断的 mp4 等）会死循环（真机 14 秒 130 次 startPlayback）。
 *
 * 判定规则：
 * - 启动时把当前在线的网络登记为基线（[baseline]），基线上的 `onAvailable` 不算「恢复」；
 * - 只有**之前在线、后来 `onLost` 了**的网络重新出现，或者基线之后**全新**出现的网络，
 *   才算一次「恢复」事件；
 * - 同一个网络连着来多条 `onAvailable` 只算一次；
 * - `onLost` 只把该网络从在线集合里拿掉，不直接触发任何动作。
 *
 * 泛型参数在应用里是 `android.net.Network`，单测里用 `Int`（不依赖 Android 类型）。
 */
class NvNetworkRecoveryTracker<T> {

    /** 当前在线的网络 */
    private val online = mutableSetOf<T>()

    /** 登记启动时就在线的网络（注册回调前调一次；重复调用幂等） */
    fun baseline(networks: Collection<T>) {
        online.addAll(networks)
    }

    /**
     * 收到一条 onAvailable。返回 true = 这是一次真实的「网络恢复」，可以触发自动重连。
     *
     * 在线的（含基线与已见过的）重复来 → false；不在线的出现 → 进在线集合并返回 true。
     */
    fun onAvailable(network: T): Boolean {
        if (online.contains(network)) return false
        online.add(network)
        return true
    }

    /** 收到 onLost：只更新在线集合，不触发任何动作 */
    fun onLost(network: T) {
        online.remove(network)
    }

    /** 当前在线网络快照（诊断/测试用） */
    fun onlineSnapshot(): Set<T> = online.toSet()
}
