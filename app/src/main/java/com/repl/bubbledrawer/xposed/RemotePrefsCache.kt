package com.repl.bubbledrawer.xposed

import android.content.SharedPreferences
import android.os.SystemClock

/**
 * 远程 [SharedPreferences] 的带 TTL 快照缓存。
 *
 * 热路径（小窗钩子、联系人条帧循环、触摸回调、2 秒裁剪看门狗）重复调 [RemotePrefs.read] 会反复读取
 * 全部 ~70 个键并解析黑名单字符串。监听变更时仅标记脏位，下一次 [get] 再惰性重读一次；
 * 超过 [refreshIntervalMs] 后自动重读一次，兜住早期开机 LSPosed 镜像延迟到达且未触发回调的场景。
 */
class RemotePrefsCache(
    private val prefs: SharedPreferences,
    private val refreshIntervalMs: Long = DEFAULT_REFRESH_MS,
    private val clock: () -> Long = SystemClock::uptimeMillis,
) {
    @Volatile
    private var dirty = true

    @Volatile
    private var cached: RemotePrefs.Snapshot? = null

    @Volatile
    private var lastReadAt = 0L

    /** 强引用持有：SharedPreferences 对 listener 只持弱引用。 */
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        dirty = true
    }

    init {
        runCatching { prefs.registerOnSharedPreferenceChangeListener(listener) }
    }

    fun get(): RemotePrefs.Snapshot {
        val now = clock()
        val snap = cached
        if (snap != null && !dirty && now - lastReadAt < refreshIntervalMs) {
            return snap
        }
        val fresh = RemotePrefs.read(prefs)
        cached = fresh
        lastReadAt = now
        dirty = false
        return fresh
    }

    fun invalidate() {
        dirty = true
    }

    fun close() {
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        const val DEFAULT_REFRESH_MS = 2_500L
    }
}
