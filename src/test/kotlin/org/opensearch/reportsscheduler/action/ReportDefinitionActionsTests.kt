/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.action

import com.nhaarman.mockitokotlin2.any
import com.nhaarman.mockitokotlin2.mock
import com.nhaarman.mockitokotlin2.whenever
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.opensearch.cluster.service.ClusterService
import org.opensearch.common.settings.ClusterSettings
import org.opensearch.common.settings.Settings
import org.opensearch.common.xcontent.XContentHelper
import org.opensearch.common.xcontent.XContentType
import org.opensearch.commons.authuser.User
import org.opensearch.core.common.bytes.BytesReference
import org.opensearch.reportsscheduler.createReportDefinitionDetails
import org.opensearch.reportsscheduler.index.ReportDefinitionsIndex
import org.opensearch.reportsscheduler.model.UpdateReportDefinitionRequest
import org.opensearch.reportsscheduler.security.UserAccessManager
import org.opensearch.reportsscheduler.settings.PluginSettings
import org.opensearch.reportsscheduler.util.NotificationsClientStub

internal class ReportDefinitionActionsTests {
    private val client = NotificationsClientStub()
    private val owner = User("owner", listOf("owner-backend-role"), listOf("owner-role"), listOf())
    private val editor = User("editor", listOf("editor-backend-role"), listOf("editor-role"), listOf())
    private val storedDefinition = createReportDefinitionDetails().copy(
        id = "definition-id",
        tenant = "",
        access = UserAccessManager.getAllAccessInfo(owner)
    )

    @BeforeEach
    fun setUp() {
        val clusterService: ClusterService = mock(defaultAnswer = Mockito.RETURNS_DEEP_STUBS)
        whenever(clusterService.state().routingTable.hasIndex(any<String>())).thenReturn(true)
        whenever(clusterService.settings).thenReturn(Settings.EMPTY)
        whenever(clusterService.clusterSettings)
            .thenReturn(ClusterSettings(Settings.EMPTY, ClusterSettings.BUILT_IN_CLUSTER_SETTINGS + PluginSettings.getAllSettings()))
        PluginSettings.addSettingsUpdateConsumer(clusterService)
        client.documents["definition-id"] = BytesReference.bytes(storedDefinition.toXContent()!!).utf8ToString()
        ReportDefinitionsIndex.initialize(client, clusterService)
    }

    @Test
    fun `test an edited definition takes the access of the user who saves it`() {
        ReportDefinitionActions.update(
            UpdateReportDefinitionRequest("definition-id", storedDefinition.reportDefinition),
            editor
        )

        val savedDocument = XContentHelper.convertToMap(client.updates.single().doc().source(), false, XContentType.JSON).v2()
        assertEquals(UserAccessManager.getAllAccessInfo(editor), savedDocument["access"])
    }
}
