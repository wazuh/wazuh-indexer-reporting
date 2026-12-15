/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.security

import kotlinx.coroutines.ThreadContextElement
import org.opensearch.common.settings.Settings
import org.opensearch.common.util.concurrent.ThreadContext
import org.opensearch.commons.InjectSecurity
import org.opensearch.commons.authuser.User
import kotlin.coroutines.CoroutineContext

/**
 * Coroutine context element that runs the delivery of a report as [user].
 *
 * Delivery runs in a background coroutine, which does not carry the thread context of the request that
 * created the report. Each time the coroutine resumes, this element stashes the thread's context and injects
 * the user's roles and user info. The security plugin then evaluates the delivery's calls against those roles,
 * and the Notifications plugin filters channels by the user's backend roles. Each time the coroutine suspends,
 * the thread's previous context comes back, so the user's identity never stays on a shared thread.
 *
 * Blank roles are left out. A user without other roles, or no user at all, gets [NO_ROLES] instead: an empty
 * role list is not injected, and a blank role makes the security plugin reject the injected roles, and in both
 * cases the calls would run with the plugin's own privileges.
 */
internal class DeliveryUserContextElement(
    private val threadContext: ThreadContext,
    private val user: User?
) : ThreadContextElement<ThreadContext.StoredContext> {

    companion object Key : CoroutineContext.Key<DeliveryUserContextElement> {
        /**
         * Role injected for a user without roles. No security configuration defines it, so it grants no
         * permission, and the security plugin refuses the delivery's calls.
         */
        const val NO_ROLES = "reports_delivery_no_roles"
        private const val INJECTOR_ID = "report-delivery"
    }

    override val key: CoroutineContext.Key<*>
        get() = Key

    override fun updateThreadContext(context: CoroutineContext): ThreadContext.StoredContext {
        val previous = threadContext.stashContext()
        val injector = InjectSecurity(INJECTOR_ID, Settings.EMPTY, threadContext)
        injector.injectRoles(user?.roles?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } ?: listOf(NO_ROLES))
        injector.injectUserInfo(user)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: ThreadContext.StoredContext) {
        oldState.restore()
    }
}
