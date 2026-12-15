/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.opensearch.commons.authuser.User

internal class UserAccessManagerTests {

    @Test
    fun `test the user rebuilt from the access info keeps its roles and backend roles apart`() {
        val user = User("report-user", listOf("backend-role-1", "backend-role-2"), listOf("role-1", "role-2"), listOf())

        val rebuilt = UserAccessManager.getUserFromAccess(UserAccessManager.getAllAccessInfo(user))

        assertEquals("report-user", rebuilt?.name)
        assertEquals(listOf("role-1", "role-2"), rebuilt?.roles)
        assertEquals(listOf("backend-role-1", "backend-role-2"), rebuilt?.backendRoles)
    }

    @Test
    fun `test no access info gives no user`() {
        assertNull(UserAccessManager.getUserFromAccess(listOf()))
    }
}
