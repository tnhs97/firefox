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
    private data class Candidate(
        val createdAt: Long,
        val initialUrl: String,
        val currentUrl: String = initialUrl,
        val seenUrls: Set<String> = setOf(initialUrl),
        val appIntentObserved: Boolean = false,
    )

    private val lock = Any()
    private val candidates = mutableMapOf<String, Candidate>()

    override fun invoke(
        store: Store<BrowserState, BrowserAction>,
        next: (BrowserAction) -> Unit,
        action: BrowserAction,
    ) {
        synchronized(lock) {
            when (action) {
                is TabListAction.AddTabAction -> {
                    val tab = action.tab
                    if (store.state.findTab(tab.id) == null && tab.isHandoffCandidate()) {
                        candidates[tab.id] = Candidate(createdAt = tab.createdAt, initialUrl = tab.content.url)
                    }
                }
                is EngineAction.LoadUrlAction -> {
                    val tab = store.state.findTab(action.tabId)
                    val candidate = candidates[action.tabId]
                    // Only the initial load issued before an engine is attached may keep a candidate.
                    if (
                        candidate != null &&
                            (tab?.engineState?.engineSession != null || action.url != candidate.initialUrl)
                    ) {
                        candidates.remove(action.tabId)
                    }
                }
                is EngineAction.OptimizedLoadUrlTriggeredAction -> candidates.remove(action.tabId)
                is EngineAction.LoadDataAction -> candidates.remove(action.tabId)
                is EngineAction.ReloadAction -> candidates.remove(action.tabId)
                is EngineAction.GoBackAction -> candidates.remove(action.tabId)
                is EngineAction.GoForwardAction -> candidates.remove(action.tabId)
                is EngineAction.GoToHistoryIndexAction -> candidates.remove(action.tabId)
                is ContentAction.UpdateAppIntentAction -> {
                    candidates[action.sessionId]?.let { candidate ->
                        candidates[action.sessionId] = candidate.copy(appIntentObserved = true)
                    }
                }
                is ContentAction.UpdateLoadRequestAction -> {
                    val candidate = candidates[action.sessionId]
                    if (candidate != null) {
                        val requestUrl = action.loadRequest.url
                        if (
                            (candidate.appIntentObserved && requestUrl != candidate.currentUrl) ||
                                (requestUrl != candidate.currentUrl && requestUrl in candidate.seenUrls)
                        ) {
                            candidates.remove(action.sessionId)
                        }
                    }
                }
                is ContentAction.UpdateUrlAction -> {
                    if (action.hasUserGesture) {
                        candidates.remove(action.sessionId)
                    } else {
                        updateCandidateUrl(action.sessionId, action.url)
                    }
                }
                else -> Unit
            }
        }

        next(action)

        synchronized(lock) {
            if (candidates.isNotEmpty()) {
                candidates.entries.removeAll { (id, candidate) ->
                    val tab = store.state.findTab(id)
                    tab == null || !tab.matchesCandidate(candidate)
                }
            }
        }
    }

    /**
     * Removes the requesting tab only if it is still an unused handoff to a resolved app.
     *
     * @return `true` if the handoff tab was removed, `false` otherwise.
     */
    fun onAppLaunched(
        store: Store<BrowserState, BrowserAction>,
        session: SessionState,
        intent: Intent,
    ): Boolean {
        val candidate = synchronized(lock) { candidates.remove(session.id) } ?: return false
        val tab = store.state.findTab(session.id) ?: return false
        // AppLinksUseCases leaves intent.component null when Android's resolver/chooser will be shown.
        if (
            intent.component != null &&
                store.state.selectedTabId == tab.id &&
                tab.matchesRequest(candidate, session)
        ) {
            store.dispatch(TabListAction.RemoveTabAction(tab.id))
            return true
        }
        return false
    }

    private fun updateCandidateUrl(sessionId: String, newUrl: String) {
        val candidate = candidates[sessionId] ?: return
        if (newUrl == candidate.currentUrl) return

        // Disqualify any URL change after an app-link prompt/intent was already observed,
        // or if the tab navigates back to a previously visited URL (e.g., A -> B -> A).
        if (candidate.appIntentObserved || newUrl in candidate.seenUrls) {
            candidates.remove(sessionId)
            return
        }

        candidates[sessionId] =
            candidate.copy(
                currentUrl = newUrl,
                seenUrls = candidate.seenUrls + newUrl,
            )
    }

    private fun TabSessionState.isHandoffCandidate() =
        (source is SessionState.Source.External.ActionView || parentId != null) &&
            source !is SessionState.Source.External.CustomTab &&
            source != SessionState.Source.Internal.CustomTab &&
            isUnused()

    private fun TabSessionState.matchesCandidate(candidate: Candidate) =
        isUnused() && createdAt == candidate.createdAt && content.url == candidate.currentUrl

    private fun TabSessionState.matchesRequest(candidate: Candidate, session: SessionState) =
        session is TabSessionState &&
            session.createdAt == candidate.createdAt &&
            matchesCandidate(candidate) &&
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
