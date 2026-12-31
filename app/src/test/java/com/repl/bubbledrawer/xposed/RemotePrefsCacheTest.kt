package com.repl.bubbledrawer.xposed

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePrefsCacheTest {

    private class FakeSharedPreferences : SharedPreferences {
        private val data = HashMap<String, Any?>()
        private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()
        var readCount = 0

        fun putValue(key: String, value: Any?, notify: Boolean = true) {
            if (value == null) data.remove(key) else data[key] = value
            if (notify) {
                listeners.toList().forEach { it.onSharedPreferenceChanged(this, key) }
            }
        }

        fun listenerCount(): Int = listeners.size

        override fun getAll(): MutableMap<String, *> {
            readCount++
            return HashMap(data)
        }

        override fun getString(key: String?, defValue: String?): String? {
            readCount++
            return data[key] as? String ?: defValue
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            readCount++
            return data[key] as? MutableSet<String> ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int {
            readCount++
            return data[key] as? Int ?: defValue
        }

        override fun getLong(key: String?, defValue: Long): Long {
            readCount++
            return data[key] as? Long ?: defValue
        }

        override fun getFloat(key: String?, defValue: Float): Float {
            readCount++
            return data[key] as? Float ?: defValue
        }

        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            readCount++
            return data[key] as? Boolean ?: defValue
        }

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.remove(listener)
        }
    }

    @Test
    fun remotePrefsCacheReusesSnapshotWithinTtlAndRefreshesOnChangeAndExpiry() {
        var now = 1_000L
        val prefs = FakeSharedPreferences()
        prefs.putValue(RemotePrefs.KEY_FREEFORM, true, notify = false)

        val cache = RemotePrefsCache(prefs, refreshIntervalMs = 2_500L, clock = { now })
        val first = cache.get()
        assertTrue(first.freeform)
        val readsAfterFirst = prefs.readCount
        assertTrue(readsAfterFirst > 0)

        now += 500L
        val second = cache.get()
        assertSame("TTL 内且未脏时应直接复用快照实例", first, second)
        assertEquals("TTL 内不应重新读取 SharedPreferences", readsAfterFirst, prefs.readCount)

        // 变更监听只标脏位，不在回调内立即读
        prefs.putValue(RemotePrefs.KEY_FREEFORM, false, notify = true)
        assertEquals("回调不应立即触发重读", readsAfterFirst, prefs.readCount)

        val third = cache.get()
        assertFalse(third.freeform)
        val readsAfterDirty = prefs.readCount
        assertTrue(readsAfterDirty > readsAfterFirst)

        // 静默更新（未触发监听），超过 TTL 后应自动重读自愈
        prefs.putValue(RemotePrefs.KEY_FREEFORM, true, notify = false)
        now += 2_500L
        val fourth = cache.get()
        assertTrue(fourth.freeform)
        assertTrue(prefs.readCount > readsAfterDirty)

        assertEquals(1, prefs.listenerCount())
        cache.close()
        assertEquals(0, prefs.listenerCount())
    }

    @Test
    fun lightOpenWatcherCachesEvenWhenDisabledAndOnlyInvalidatesOnLightOpenKeys() {
        var now = 10_000L
        val prefs = FakeSharedPreferences()
        prefs.putValue(RemotePrefs.KEY_LIGHT_OPEN_ENABLED, false, notify = false)

        val watcher = LightOpenWatcher(prefs, clock = { now })
        val initialReads = prefs.readCount
        assertFalse(watcher.current().enabled)
        assertEquals("Bug #1 回归：关闭状态也必须命中缓存，不能每次重读", initialReads, prefs.readCount)

        now += 500L
        assertFalse(watcher.current().enabled)
        assertEquals(initialReads, prefs.readCount)

        // 无关 key 变更不应标脏
        prefs.putValue(RemotePrefs.KEY_FREEFORM, true, notify = true)
        assertFalse(watcher.current().enabled)
        assertEquals(initialReads, prefs.readCount)

        // light_open_* key 变更只标脏，下次 current() 才重读
        prefs.putValue(RemotePrefs.KEY_LIGHT_OPEN_ENABLED, true, notify = true)
        assertEquals(initialReads, prefs.readCount)
        assertTrue(watcher.current().enabled)
        val readsAfterToggle = prefs.readCount
        assertTrue(readsAfterToggle > initialReads)

        // 超过 2s 后自动重读
        prefs.putValue(RemotePrefs.KEY_LIGHT_OPEN_ENABLED, false, notify = false)
        now += 2_000L
        assertFalse(watcher.current().enabled)
        assertTrue(prefs.readCount > readsAfterToggle)

        assertEquals(1, prefs.listenerCount())
        watcher.close()
        assertEquals(0, prefs.listenerCount())
    }
}
