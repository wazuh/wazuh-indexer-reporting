/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.index

import com.nhaarman.mockitokotlin2.mock
import com.nhaarman.mockitokotlin2.whenever
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.opensearch.cluster.service.ClusterService
import org.opensearch.commons.authuser.User
import org.opensearch.reportsscheduler.createReportDefinitionDetails
import org.opensearch.reportsscheduler.createReportInstance
import org.opensearch.reportsscheduler.model.ReportDefinition
import org.opensearch.reportsscheduler.model.ReportInstance
import org.opensearch.reportsscheduler.util.NotificationsClientStub
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.INDEXED_ID
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.SLACK_CHANNEL_ID

internal class ReportInstancesIndexTests {
    private val notifications = NotificationsClientStub()

    private val reportInstance: ReportInstance = run {
        val details = createReportDefinitionDetails()
        val delivery = ReportDefinition.Delivery("Report title", "Report link: {{reportLink}}", null, listOf(SLACK_CHANNEL_ID))
        createReportInstance().copy(
            reportDefinitionDetails = details.copy(reportDefinition = details.reportDefinition.copy(delivery = delivery))
        )
    }

    @BeforeEach
    fun setUp() {
        val clusterService: ClusterService = mock(defaultAnswer = Mockito.RETURNS_DEEP_STUBS)
        whenever(clusterService.state().routingTable.hasIndex(ReportInstancesIndex.REPORT_INSTANCES_INDEX_NAME)).thenReturn(true)
        ReportInstancesIndex.initialize(notifications, clusterService)
    }

    @Test
    fun `test creating a report instance does not deliver it`() {
        assertEquals(INDEXED_ID, ReportInstancesIndex.createReportInstance(reportInstance))

        // Long enough for a background delivery to have read its channel.
        Thread.sleep(1000)
        assertTrue(notifications.configReads.isEmpty())
        assertTrue(notifications.sends.isEmpty())
    }

    @Test
    fun `test creating and delivering a report instance delivers it as the given user`() {
        val user = User("report-user", listOf("backend-role"), listOf("reports-role"), listOf())

        assertEquals(INDEXED_ID, ReportInstancesIndex.createAndDeliverReportInstance(reportInstance, user))

        notifications.awaitSends(1)
        assertEquals(listOf(NotificationsClientStub.ConfigRead(SLACK_CHANNEL_ID, "plugin|reports-role")), notifications.configReads)
        assertEquals(listOf(SLACK_CHANNEL_ID), notifications.sends.single().channelIds)
    }
}
