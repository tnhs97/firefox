/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.browser.applinks

import android.content.ComponentName
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import mozilla.components.browser.state.action.ContentAction
import mozilla.components.browser.state.action.CustomTabListAction
import mozilla.components.browser.state.action.EngineAction
import mozilla.components.browser.state.action.TabListAction
import mozilla.components.browser.state.selector.findTab
import mozilla.components.browser.state.state.AppIntentState
import mozilla.components.browser.state.state.BrowserState
import mozilla.components.browser.state.state.LoadRequestState
import mozilla.components.browser.state.state.SessionState
import mozilla.components.browser.state.state.createCustomTab
import mozilla.components.browser.state.state.createTab
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.concept.engine.history.HistoryItem
import mozilla.components.support.test.mock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppLinkHandoffMiddlewareTest {
    private val url = "https://example.com/app"
    private val parent = createTab("https://mozilla.org", id = "parent")
    private val middleware = AppLinkHandoffMiddleware()
    private val store =
        BrowserStore(
            initialState = BrowserState(tabs = listOf(parent), selectedTabId = parent.id),
            middleware = listOf(middleware),
        )
    private val intent = Intent().apply { component = ComponentName("example.app", "MainActivity") }

    @Test
    fun `A new child handoff closes and selects its parent`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))

        assertTrue(middleware.onAppLaunched(store, tab, intent))

        assertNull(store.state.findTab(tab.id))
        assertEquals(parent.id, store.state.selectedTabId)
        assertNotNull(store.state.findTab(parent.id))
    }

    @Test
    fun `A target blank child tab transitioning from about blank to an app link closes`() {
        val tab = createTab("about:blank", parent = parent, engineSession = mock())
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(
            ContentAction.UpdateLoadRequestAction(
                tab.id,
                LoadRequestState(url = url, triggeredByRedirect = false, triggeredByWebContent = true),
            )
        )
        store.dispatch(ContentAction.UpdateUrlAction(tab.id, url))
        val updatedTab = requireNotNull(store.state.findTab(tab.id))

        assertTrue(middleware.onAppLaunched(store, updatedTab, intent))

        assertNull(store.state.findTab(tab.id))
        assertEquals(parent.id, store.state.selectedTabId)
    }

    @Test
    fun `An external handoff following an HTTP redirect before interception closes`() {
        val shortUrl = "https://t.co/redirect"
        val tab = createTab(shortUrl, source = SessionState.Source.External.ActionView(null))
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(EngineAction.LoadUrlAction(tab.id, shortUrl))
        store.dispatch(
            ContentAction.UpdateLoadRequestAction(
                tab.id,
                LoadRequestState(url = url, triggeredByRedirect = true, triggeredByWebContent = false),
            )
        )
        store.dispatch(ContentAction.UpdateUrlAction(tab.id, url))
        val redirectedTab = requireNotNull(store.state.findTab(tab.id))

        assertTrue(middleware.onAppLaunched(store, redirectedTab, intent))

        assertNull(store.state.findTab(tab.id))
    }

    @Test
    fun `A new external handoff closes in normal and private browsing`() {
        listOf(false, true).forEach { private ->
            val tab =
                createTab(
                    url,
                    private = private,
                    source = SessionState.Source.External.ActionView(null),
                )
            store.dispatch(TabListAction.AddTabAction(tab, select = true))
            store.dispatch(EngineAction.LoadUrlAction(tab.id, url))

            assertTrue(middleware.onAppLaunched(store, tab, intent))

            assertNull(store.state.findTab(tab.id))
        }
    }

    @Test
    fun `Closing the only remaining tab returns true and clears selection`() {
        val isolatedMiddleware = AppLinkHandoffMiddleware()
        val isolatedStore =
            BrowserStore(
                initialState = BrowserState(),
                middleware = listOf(isolatedMiddleware),
            )
        val tab = createTab(url, source = SessionState.Source.External.ActionView(null))
        isolatedStore.dispatch(TabListAction.AddTabAction(tab, select = true))

        assertTrue(isolatedMiddleware.onAppLaunched(isolatedStore, tab, intent))

        assertNull(isolatedStore.state.findTab(tab.id))
        assertNull(isolatedStore.state.selectedTabId)
    }

    @Test
    fun `An existing blank external tab is preserved`() {
        val tab = createTab(url, source = SessionState.Source.External.ActionView(null))
        val existingMiddleware = AppLinkHandoffMiddleware()
        val existingStore =
            BrowserStore(
                initialState = BrowserState(tabs = listOf(tab), selectedTabId = tab.id),
                middleware = listOf(existingMiddleware),
            )

        assertFalse(existingMiddleware.onAppLaunched(existingStore, tab, intent))

        assertNotNull(existingStore.state.findTab(tab.id))
    }

    @Test
    fun `Restored and manually opened tabs are preserved`() {
        listOf(
                createTab(url, parent = parent, restored = true),
                createTab(url, source = SessionState.Source.Internal.NewTab),
                createTab(url, parent = parent, engineSessionState = mock()),
                createTab(url, parent = parent, source = SessionState.Source.External.CustomTab(null)),
                createTab(url, parent = parent, source = SessionState.Source.Internal.CustomTab),
            )
            .forEach { tab ->
                store.dispatch(TabListAction.AddTabAction(tab, select = true))

                assertFalse(middleware.onAppLaunched(store, tab, intent))

                assertNotNull(store.state.findTab(tab.id))
            }
    }

    @Test
    fun `Custom tabs are preserved`() {
        val tab = createCustomTab(url)
        store.dispatch(CustomTabListAction.AddCustomTabAction(tab))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertEquals(listOf(parent), store.state.tabs)
        assertEquals(listOf(tab), store.state.customTabs)
    }

    @Test
    fun `A chooser launch preserves the handoff tab`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))

        assertFalse(middleware.onAppLaunched(store, tab, Intent()))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `Switching tabs while a prompt is open preserves both tabs`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(TabListAction.SelectTabAction(parent.id))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertEquals(setOf(parent.id, tab.id), store.state.tabs.map { it.id }.toSet())
        assertEquals(parent.id, store.state.selectedTabId)
    }

    @Test
    fun `Navigating away and back while a prompt is open permanently disqualifies the tab`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(ContentAction.UpdateUrlAction(tab.id, "https://mozilla.org"))
        store.dispatch(ContentAction.UpdateUrlAction(tab.id, url))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `Navigating to a new URL after an app intent was observed permanently disqualifies the tab`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(ContentAction.UpdateAppIntentAction(tab.id, AppIntentState(url, intent)))
        store.dispatch(ContentAction.UpdateUrlAction(tab.id, "https://mozilla.org"))
        val navigatedTab = requireNotNull(store.state.findTab(tab.id))

        assertFalse(middleware.onAppLaunched(store, navigatedTab, intent))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `A tab that has painted content stays open even after the paint flag resets`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(ContentAction.UpdateFirstContentfulPaintStateAction(tab.id, true))
        store.dispatch(ContentAction.UpdateFirstContentfulPaintStateAction(tab.id, false))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `A tab that has history stays open even if its history is subsequently empty`() {
        val tab = createTab(url, parent = parent)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(ContentAction.UpdateHistoryStateAction(tab.id, listOf(HistoryItem("Page", url)), 0))
        store.dispatch(ContentAction.UpdateHistoryStateAction(tab.id, emptyList(), 0))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `A new navigation in an existing engine preserves the tab`() {
        val tab = createTab(url, parent = parent, engineSession = mock())
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(EngineAction.LoadUrlAction(tab.id, url))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `A stale prompt cannot close a replacement tab with the same ID`() {
        val tab = createTab(url, parent = parent, createdAt = 1L)
        store.dispatch(TabListAction.AddTabAction(tab, select = true))
        store.dispatch(TabListAction.RemoveTabAction(tab.id))
        val replacement = tab.copy(createdAt = 2L)
        store.dispatch(TabListAction.AddTabAction(replacement, select = true))

        assertFalse(middleware.onAppLaunched(store, tab, intent))

        assertNotNull(store.state.findTab(tab.id))
    }

    @Test
    fun `Concurrent store dispatches and onAppLaunched calls do not race`() {
        val executor = Executors.newFixedThreadPool(2)
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(2)
        val tabs = (1..200).map { createTab("$url/$it", parent = parent) }

        executor.submit {
            try {
                tabs.forEach { tab ->
                    store.dispatch(TabListAction.AddTabAction(tab, select = true))
                    store.dispatch(ContentAction.UpdateUrlAction(tab.id, "${tab.content.url}/redirect"))
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                latch.countDown()
            }
        }
        executor.submit {
            try {
                tabs.forEach { tab ->
                    store.state.findTab(tab.id)?.let { current ->
                        middleware.onAppLaunched(store, current, intent)
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                latch.countDown()
            }
        }

        latch.await()
        executor.shutdownNow()
        assertNull(failure.get())
    }
}
