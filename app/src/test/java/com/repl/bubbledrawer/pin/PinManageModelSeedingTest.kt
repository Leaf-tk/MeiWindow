package com.repl.bubbledrawer.pin

import androidx.compose.runtime.MutableState
import com.repl.bubbledrawer.data.PinnedRef
import com.repl.bubbledrawer.pinyin.BubbleApp
import com.repl.bubbledrawer.shortcut.ShortcutItem
import com.repl.bubbledrawer.shortcut.ShortcutType
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PinManageModelSeedingTest {

    private val wechat = BubbleApp("com.tencent.mm", "微信", sortKey = "WEIXIN", initials = "WX")
    private val qq = BubbleApp("com.tencent.mobileqq", "QQ", sortKey = "QQ", initials = "QQ")
    private val alipay = BubbleApp("com.eg.android.AlipayGphone", "支付宝", sortKey = "ZHIFUBAO", initials = "ZFB")

    private val scanShortcut = ShortcutItem(
        id = "scan",
        packageName = "com.tencent.mm",
        label = "扫一扫",
        subLabel = "微信",
        type = ShortcutType.APP_SHORTCUT,
    )
    private val desktopShortcut = ShortcutItem(
        id = "desk1",
        packageName = "com.miui.calculator",
        label = "计算器",
        type = ShortcutType.DESKTOP_PINNED,
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> setState(model: PinManageModel, name: String, value: List<T>) {
        val field = PinManageModel::class.java.declaredFields.first {
            it.name == name || it.name == "$name\$delegate"
        }
        field.isAccessible = true
        (field.get(model) as MutableState<List<T>>).value = value
    }

    @Test
    fun synchronousSeedingPopulatesFrameOneWithoutReload() {
        var shortcutLoaderCalls = 0
        val seedApps = persistentListOf(wechat, qq, alipay)
        val model = PinManageModel(
            loadApps = { seedApps },
            pinsOf = { listOf(PinnedRef(wechat.packageName, 0)) },
            onOrderChange = {},
            recommendConfig = { true to 2 },
            loadShortcuts = { _ ->
                shortcutLoaderCalls++
                emptyList<ShortcutItem>() to emptyList()
            },
            mainDispatcher = Dispatchers.Unconfined,
            seedApps = seedApps,
            seedRecommendations = listOf(qq),
            seedShortcuts = listOf(scanShortcut) to listOf(desktopShortcut),
            shortcutsFresh = { true },
        )

        assertEquals(3, model.apps.size)
        assertTrue(model.cells.any { it is Cell.Pin && it.app.packageName == wechat.packageName })
        assertTrue(model.cells.any { it is Cell.App && it.section == "推荐" && it.app.packageName == qq.packageName })
        assertEquals("★", model.letters.first())
        assertEquals(listOf(scanShortcut), model.appShortcuts)
        assertEquals(listOf(desktopShortcut), model.desktopShortcuts)
        assertEquals(2, model.functionLoaded)
        assertEquals(2, model.functionTotal)

        // shortcutsFresh() == true 时 reload() 不应重复扫快捷方式
        model.reload()
        assertEquals(0, shortcutLoaderCalls)
        model.release()
    }

    @Test
    fun memoizedGettersReuseInstancesAndInvalidateOnStateOrReflectionChanges() {
        var storedPins = listOf(PinnedRef(wechat.packageName, 0))
        val seedApps = persistentListOf(wechat, qq, alipay)
        val model = PinManageModel(
            loadApps = { seedApps },
            pinsOf = { storedPins },
            onOrderChange = { storedPins = it },
            recommendConfig = { false to 0 },
            mainDispatcher = Dispatchers.Unconfined,
            seedApps = seedApps,
            seedShortcuts = listOf(scanShortcut) to emptyList(),
        )

        val all1 = model.allShortcuts
        val all2 = model.allShortcuts
        assertSame(all1, all2)

        val grp1 = model.groupedFunctions
        val grp2 = model.groupedFunctions
        assertSame(grp1, grp2)

        val letters1 = model.functionLetters
        val letters2 = model.functionLetters
        assertSame(letters1, letters2)

        val vis1 = model.visibleCells
        val vis2 = model.visibleCells
        assertSame(vis1, vis2)

        val disp1 = model.displayedCells
        val disp2 = model.displayedCells
        assertSame(disp1, disp2)

        // 反射注入 MutableState（兼容现有单测方式）必须使缓存失效
        setState(model, "appShortcuts", listOf(scanShortcut, desktopShortcut))
        val all3 = model.allShortcuts
        assertNotSame(all1, all3)
        assertEquals(2, all3.size)
        assertNotSame(grp1, model.groupedFunctions)
        assertNotSame(letters1, model.functionLetters)

        // 搜索条件变化使 displayedCells 失效
        model.startSearch()
        model.searchQuery = "QQ"
        val dispSearch = model.displayedCells
        assertNotSame(disp1, dispSearch)
        assertSame(dispSearch, model.displayedCells)
        assertTrue(dispSearch.any { it is Cell.App && it.app.packageName == qq.packageName })

        // 收藏切换使 cells / visibleCells 失效
        model.cancelSearch()
        model.togglePin(alipay)
        assertNotSame(vis1, model.visibleCells)
        assertTrue(model.cells.any { it is Cell.Pin && it.app.packageName == alipay.packageName })

        model.release()
    }
}
