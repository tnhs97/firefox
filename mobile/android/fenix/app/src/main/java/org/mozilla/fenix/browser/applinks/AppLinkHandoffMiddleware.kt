/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.browser.applinks

import android.content.Intent
import mozilla.components.browser.state.action.BrowserAction
import mozilla.components.browser.state.action.ContentAction
import mozilla.components.browser.state.action.EngineAction
import mozilla.components.browser.state.action.TabListAction
import mozilla.components.browser.state.selector.findTab
import mozilla.components.browser.state.state.BrowserState
import mozilla.components.browser.state.state.SessionState
import mozilla.components.browser.state.state.TabSessionState
import mozilla.components.lib.state.Middleware
import mozilla.components.lib.state.Store

/** Tracks new, unused link tabs so a successful app handoff can remove only its own tab. */
class AppLinkHandoffMiddleware : Middleware<BrowserState, BrowserAction> {
    private val candidates = mutableMapOf<String, TabSessionState>()

    override fun invoke(
        store: Store<BrowserState, BrowserAction>,
        next: (BrowserAction) -> Unit,
        action: BrowserAction,
    ) {
        when (action) {
            is TabListAction.AddTabAction -> {
                val tab = action.tab
                if (store.state.findTab(tab.id) == null && tab.isHandoffCandidate()) {
                    candidates[tab.id] = tab
                }
            }
            is EngineAction.LoadUrlAction -> {
                val tab = store.state.findTab(action.tabId)
                // Only the initial load issued before an engine is attached may keep a candidate.
                if (tab?.engineState?.engineSession != null || action.url != candidates[action.tabId]?.content?.url) {
                    candidates.remove(action.tabId)
                }
            }
            is EngineAction.OptimizedLoadUrlTriggeredAction -> candidates.remove(action.tabId)
            is EngineAction.LoadDataAction -> candidates.remove(action.tabId)
            is EngineAction.ReloadAction -> candidates.remove(action.tabId)
            is EngineAction.GoBackAction -> candidates.remove(action.tabId)
            is EngineAction.GoForwardAction -> candidates.remove(action.tabId)
            is EngineAction.GoToHistoryIndexAction -> candidates.remove(action.tabId)
            is ContentAction.UpdateLoadRequestAction -> {
                if (action.loadRequest.url != candidates[action.sessionId]?.content?.url) {
                    candidates.remove(action.sessionId)
                }
            }
            else -> Unit
        }

        next(action)

        candidates.entries.removeAll { (id, initial) ->
            val tab = store.state.findTab(id)
            tab == null || !tab.matchesInitial(initial)
        }
    }

    /** Removes the requesting tab only if it is still an unused handoff to a resolved app. */
    fun onAppLaunched(
        store: Store<BrowserState, BrowserAction>,
        session: SessionState,
        intent: Intent,
    ) {
        synchronized(store) {
            val initial = candidates.remove(session.id) ?: return
            val tab = store.state.findTab(session.id) ?: return
            if (
                intent.component != null && store.state.selectedTabId == tab.id && tab.matchesRequest(initial, session)
            ) {
                store.dispatch(TabListAction.RemoveTabAction(tab.id))
            }
        }
    }

    private fun TabSessionState.isHandoffCandidate() =
        (source is SessionState.Source.External.ActionView || parentId != null) &&
            source !is SessionState.Source.External.CustomTab &&
            source != SessionState.Source.Internal.CustomTab &&
            isUnused()

    private fun TabSessionState.matchesInitial(initial: TabSessionState) =
        isUnused() && createdAt == initial.createdAt && content.url == initial.content.url

    private fun TabSessionState.matchesRequest(initial: TabSessionState, session: SessionState) =
        session is TabSessionState &&
            session.createdAt == initial.createdAt &&
            matchesInitial(initial) &&
            content.url == session.content.url &&
            content.loadRequest == session.content.loadRequest

    private fun TabSessionState.isUnused() =
        !restored &&
            engineState.engineSessionState == null &&
            !content.firstContentfulPaint &&
            content.history.items.isEmpty() &&
            !content.canGoBack &&
            !content.canGoForward &&
            !content.hasFormData
}
