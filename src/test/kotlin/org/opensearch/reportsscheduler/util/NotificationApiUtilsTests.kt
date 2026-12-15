/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.util

import kotlinx.coroutines.runBlocking
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.opensearch.commons.authuser.User
import org.opensearch.reportsscheduler.createReportDefinitionDetails
import org.opensearch.reportsscheduler.model.ReportDefinition
import org.opensearch.reportsscheduler.model.ReportDefinitionDetails
import org.opensearch.reportsscheduler.security.DeliveryUserContextElement
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.ACTIVE_RESPONSE_CHANNEL_ID
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.DENIED_CHANNEL_ID
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.FORBIDDEN_CHANNEL_ID
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.SLACK_CHANNEL_ID
import org.opensearch.reportsscheduler.util.NotificationsClientStub.Companion.WEBHOOK_CHANNEL_ID
import org.opensearch.test.MockLogAppender

internal class NotificationApiUtilsTests {
    private val notifications = NotificationsClientStub()
    private val user = User("report-user", listOf("backend-role"), listOf("reports-role"), listOf())

    private fun definitionDeliveredTo(vararg channelIds: String): ReportDefinitionDetails {
        val details = createReportDefinitionDetails()
        val delivery = ReportDefinition.Delivery("Report title", "Report link: {{reportLink}}", null, channelIds.toList())
        return details.copy(reportDefinition = details.reportDefinition.copy(delivery = delivery))
    }

    private fun deliver(details: ReportDefinitionDetails) = runBlocking {
        NotificationApiUtils.onReportInstanceCreated(notifications, details, "instance-id", user.name)
    }

    private fun sentChannelIds(): List<List<String>> = notifications.sends.map { it.channelIds }

    @Test
    fun `test a report is delivered to messaging channels`() {
        deliver(definitionDeliveredTo(SLACK_CHANNEL_ID, WEBHOOK_CHANNEL_ID))

        assertEquals(listOf(listOf(SLACK_CHANNEL_ID), listOf(WEBHOOK_CHANNEL_ID)), sentChannelIds())
    }

    @Test
    fun `test a report is never delivered to an active_response channel`() {
        deliver(definitionDeliveredTo(ACTIVE_RESPONSE_CHANNEL_ID, SLACK_CHANNEL_ID))

        assertEquals(listOf(listOf(SLACK_CHANNEL_ID)), sentChannelIds())
    }

    @Test
    fun `test a channel the user may not read is skipped and the other channels are still delivered`() {
        deliver(definitionDeliveredTo(FORBIDDEN_CHANNEL_ID, "missing-channel", SLACK_CHANNEL_ID))

        assertEquals(listOf(listOf(SLACK_CHANNEL_ID)), sentChannelIds())
    }

    @Test
    fun `test a channel the Notifications plugin refuses is logged with the reason, and a missing one as not found`() {
        val logger = LogManager.getLogger(NotificationApiUtils::class.java)
        MockLogAppender.createForLoggers(logger).use { appender ->
            appender.addExpectation(
                MockLogAppender.SeenEventExpectation(
                    "refused channel",
                    logger.name,
                    Level.WARN,
                    "Report instance instance-id was not delivered to channel $DENIED_CHANNEL_ID as user [report-user]: " +
                        "Permission denied for NotificationConfig $DENIED_CHANNEL_ID"
                )
            )
            appender.addExpectation(
                MockLogAppender.UnseenEventExpectation(
                    "refused channel logged as missing",
                    logger.name,
                    Level.ERROR,
                    "NotificationConfigInfo with id $DENIED_CHANNEL_ID was not found."
                )
            )
            appender.addExpectation(
                MockLogAppender.SeenEventExpectation(
                    "missing channel",
                    logger.name,
                    Level.ERROR,
                    "NotificationConfigInfo with id missing-channel was not found."
                )
            )

            deliver(definitionDeliveredTo(DENIED_CHANNEL_ID, "missing-channel", SLACK_CHANNEL_ID))

            appender.assertAllExpectationsMatched()
        }
        assertEquals(listOf(listOf(SLACK_CHANNEL_ID)), sentChannelIds())
    }

    @Test
    fun `test a definition without delivery or with blank channel ids reads and sends nothing`() {
        deliver(createReportDefinitionDetails())
        deliver(definitionDeliveredTo("", " "))

        assertTrue(notifications.configReads.isEmpty())
        assertTrue(notifications.sends.isEmpty())
    }

    @Test
    fun `test a background delivery reads the channel with the user's roles and sends with the user's info`() {
        NotificationApiUtils.deliverInBackground(
            notifications,
            definitionDeliveredTo(SLACK_CHANNEL_ID),
            "instance-id",
            user
        )

        notifications.awaitSends(1)
        assertEquals(listOf(NotificationsClientStub.ConfigRead(SLACK_CHANNEL_ID, "plugin|reports-role")), notifications.configReads)
        assertEquals("report-user|backend-role|reports-role", notifications.sends.single().threadContext)
    }

    @Test
    fun `test a background delivery without a user reads the channel with the role that grants nothing`() {
        NotificationApiUtils.deliverInBackground(
            notifications,
            definitionDeliveredTo(SLACK_CHANNEL_ID),
            "instance-id",
            null
        )

        // The stub does not evaluate roles, so the send still happens: the security plugin refuses the read live.
        notifications.awaitSends(1)
        assertEquals(
            listOf(NotificationsClientStub.ConfigRead(SLACK_CHANNEL_ID, "plugin|${DeliveryUserContextElement.NO_ROLES}")),
            notifications.configReads
        )
        assertNull(notifications.sends.single().threadContext)
    }
}
