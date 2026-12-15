/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.security

import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.opensearch.common.settings.Settings
import org.opensearch.common.util.concurrent.ThreadContext
import org.opensearch.commons.ConfigConstants.OPENSEARCH_SECURITY_INJECTED_ROLES
import org.opensearch.commons.ConfigConstants.OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT
import org.opensearch.commons.authuser.User
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

internal class DeliveryUserContextElementTests {
    private val threadContext = ThreadContext(Settings.EMPTY)
    private val user = User("report-user", listOf("backend-role"), listOf("reports-role", "notifications-role"), listOf())

    // A single delivery thread, so the tests can look at that thread once the coroutine is done.
    private lateinit var deliveryExecutor: ExecutorService
    private lateinit var deliveryDispatcher: ExecutorCoroutineDispatcher

    // The thread that resumes a suspended coroutine, like a transport thread answering a request.
    private lateinit var responseExecutor: ExecutorService

    private data class Identity(val roles: String?, val userInfo: String?)

    @BeforeEach
    fun setUp() {
        deliveryExecutor = Executors.newSingleThreadExecutor()
        deliveryDispatcher = deliveryExecutor.asCoroutineDispatcher()
        responseExecutor = Executors.newSingleThreadExecutor()
    }

    @AfterEach
    fun tearDown() {
        deliveryDispatcher.close()
        responseExecutor.shutdown()
    }

    private fun currentIdentity() = Identity(
        threadContext.getTransient(OPENSEARCH_SECURITY_INJECTED_ROLES),
        threadContext.getTransient(OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT)
    )

    private suspend fun suspendUntilAnotherThreadResumes() {
        suspendCoroutine<Unit> { continuation -> responseExecutor.execute { continuation.resume(Unit) } }
    }

    private fun identityOnDeliveryThread(): Identity = deliveryExecutor.submit<Identity> { currentIdentity() }.get()

    private fun runAs(deliveryUser: User?): Pair<Identity, Identity> =
        runBlocking(deliveryDispatcher + DeliveryUserContextElement(threadContext, deliveryUser)) {
            val beforeSuspension = currentIdentity()
            suspendUntilAnotherThreadResumes()
            beforeSuspension to currentIdentity()
        }

    @Test
    fun `test the delivery runs with the user's roles and user info, also after a suspension`() {
        val (beforeSuspension, afterSuspension) = runAs(user)

        val expected = Identity(
            "plugin|reports-role,notifications-role",
            "report-user|backend-role|reports-role,notifications-role"
        )
        assertEquals(expected, beforeSuspension)
        assertEquals(expected, afterSuspension)
    }

    @Test
    fun `test the delivery thread gets its previous context back`() {
        deliveryExecutor.submit { threadContext.putHeader("previous-header", "previous-value") }.get()

        runAs(user)

        assertEquals(Identity(null, null), identityOnDeliveryThread())
        assertEquals(
            "previous-value",
            deliveryExecutor.submit<String?> { threadContext.getHeader("previous-header") }.get()
        )
    }

    @Test
    fun `test a user without roles gets the role that grants nothing`() {
        val userWithoutRoles = User("report-user", listOf("backend-role"), listOf(), listOf())

        val (beforeSuspension, afterSuspension) = runAs(userWithoutRoles)

        assertEquals("plugin|${DeliveryUserContextElement.NO_ROLES}", beforeSuspension.roles)
        assertEquals("plugin|${DeliveryUserContextElement.NO_ROLES}", afterSuspension.roles)
    }

    @Test
    fun `test a user with only blank roles gets the role that grants nothing`() {
        val userWithBlankRoles = User("report-user", listOf("backend-role"), listOf("", " "), listOf())

        val (beforeSuspension, afterSuspension) = runAs(userWithBlankRoles)

        assertEquals("plugin|${DeliveryUserContextElement.NO_ROLES}", beforeSuspension.roles)
        assertEquals("plugin|${DeliveryUserContextElement.NO_ROLES}", afterSuspension.roles)
    }

    @Test
    fun `test blank roles are left out of the injected roles`() {
        val userWithABlankRole = User("report-user", listOf("backend-role"), listOf("", "reports-role"), listOf())

        val (beforeSuspension, _) = runAs(userWithABlankRole)

        assertEquals("plugin|reports-role", beforeSuspension.roles)
    }

    @Test
    fun `test no user gets the role that grants nothing and no user info`() {
        val (beforeSuspension, afterSuspension) = runAs(null)

        val expected = Identity("plugin|${DeliveryUserContextElement.NO_ROLES}", null)
        assertEquals(expected, beforeSuspension)
        assertEquals(expected, afterSuspension)
        assertNull(identityOnDeliveryThread().roles)
    }
}
