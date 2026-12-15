/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.apache.logging.log4j.LogManager
import org.opensearch.OpenSearchSecurityException
import org.opensearch.OpenSearchStatusException
import org.opensearch.commons.authuser.User
import org.opensearch.commons.notifications.NotificationsPluginInterface
import org.opensearch.commons.notifications.action.GetNotificationConfigRequest
import org.opensearch.commons.notifications.action.GetNotificationConfigResponse
import org.opensearch.commons.notifications.action.SendNotificationResponse
import org.opensearch.commons.notifications.model.ChannelMessage
import org.opensearch.commons.notifications.model.ConfigType
import org.opensearch.commons.notifications.model.EventSource
import org.opensearch.commons.notifications.model.NotificationConfigInfo
import org.opensearch.commons.notifications.model.SeverityType
import org.opensearch.core.action.ActionListener
import org.opensearch.core.rest.RestStatus
import org.opensearch.reportsscheduler.model.ReportDefinitionDetails
import org.opensearch.reportsscheduler.security.DeliveryUserContextElement
import org.opensearch.transport.client.Client
import org.opensearch.transport.client.node.NodeClient
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal object NotificationApiUtils {

    private val log = LogManager.getLogger(NotificationApiUtils::class.java)
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)

    /**
     * Channel types a report can be delivered to: the channels that carry a message. Any other type is
     * skipped. An active_response channel, for example, makes the manager run a command on agents.
     */
    private val DELIVERABLE_CONFIG_TYPES = setOf(
        ConfigType.SLACK,
        ConfigType.CHIME,
        ConfigType.MICROSOFT_TEAMS,
        ConfigType.MATTERMOST,
        ConfigType.WEBHOOK,
        ConfigType.EMAIL,
        ConfigType.SNS
    )

    /**
     * Gets a NotificationConfigInfo object by ID, or null if it does not exist. Any other error, such as the
     * Notifications plugin refusing the read to the user, is thrown.
     */
    private suspend fun getNotificationConfigInfo(client: NodeClient, id: String): NotificationConfigInfo? {
        return try {
            val res: GetNotificationConfigResponse =
                getNotificationConfig(client, GetNotificationConfigRequest(setOf(id)))
            res.searchResult.objectList.firstOrNull()
        } catch (e: OpenSearchSecurityException) {
            throw e
        } catch (e: OpenSearchStatusException) {
            if (e.status() != RestStatus.NOT_FOUND) {
                throw e
            }
            log.debug("Notification config [$id] was not found")
            null
        }
    }

    private suspend fun getNotificationConfig(
        client: NodeClient,
        getNotificationConfigRequest: GetNotificationConfigRequest
    ): GetNotificationConfigResponse {
        val getNotificationConfigResponse: GetNotificationConfigResponse =
            NotificationsPluginInterface.suspendUntil {
                this.getNotificationConfig(
                    client,
                    getNotificationConfigRequest,
                    it
                )
            }
        return getNotificationConfigResponse
    }

    /**
     * Creates and sends a notification message to a specific notification channel.
     *
     * This function generates a notification message based on the report definition details,
     * replacing placeholders in the message templates with actual report links and sends
     * the notification through the specified notification channel.
     *
     * @param client The NodeClient used to interact with OpenSearch services
     * @param configInfo The notification configuration containing channel details and settings
     * @param reportDefinitionDetails The report definition containing delivery configuration,
     *                               title, text description, and HTML description
     * @param id The unique identifier of the report instance used to build the report link
     *
     * @throws OpenSearchSecurityException If there are security-related issues during notification sending
     * @throws OpenSearchStatusException If the notification service returns an error status
     */
    private suspend fun createNotification(
        client: NodeClient,
        configInfo: NotificationConfigInfo,
        reportDefinitionDetails: ReportDefinitionDetails,
        id: String
    ) {
        val title: String = reportDefinitionDetails.reportDefinition.delivery!!.title
        val textMessage: String = reportDefinitionDetails.reportDefinition.delivery.textDescription
        val htmlMessage: String? = reportDefinitionDetails.reportDefinition.delivery.htmlDescription

        val reportLink: String =
            buildReportLink(reportDefinitionDetails.reportDefinition.source.origin, reportDefinitionDetails.tenant, id)

        // NOTE {{reportLink}} in the message is replaced by the actual link to the report.
        val body: String = textMessage.replace("{{reportLink}}", reportLink)
        val htmlBody: String? = htmlMessage?.replace("{{reportLink}}", reportLink)

        configInfo.sendNotificationWithHTML(
            client,
            title,
            body,
            htmlBody
        )
    }

    /**
     * Delivers a report to the notification channels of its definition, in the background and as [user].
     *
     * The delivery does not block the request that created the report instance. It runs with the identity
     * of [user] (see [DeliveryUserContextElement]), so the user must be allowed to read each channel, and
     * the Notifications plugin applies its own access checks for that user.
     *
     * @param client The NodeClient used to read the channels and send the notifications
     * @param reportDefinitionDetails The report definition whose delivery settings name the channels
     * @param id The id of the report instance, used to build the report link
     * @param user The user the delivery runs as: the requester of an on-demand report, or the owner of
     *             the definition of a scheduled one. Null when no user is known.
     */
    fun deliverInBackground(
        client: NodeClient,
        reportDefinitionDetails: ReportDefinitionDetails,
        id: String,
        user: User?
    ) {
        scope.launch(DeliveryUserContextElement(client.threadPool().threadContext, user)) {
            onReportInstanceCreated(client, reportDefinitionDetails, id, user?.name)
        }
    }

    /**
     * Handles the event when a report instance is created by sending notifications to all configured channels.
     *
     * This function iterates through the notification channels configured in the report definition's
     * delivery settings and sends a notification message to each channel that can receive a report. The
     * notification includes the report details and a direct link to access the generated report. A channel
     * that cannot be read, cannot receive reports or fails to send is logged and skipped; the other channels
     * are still delivered.
     *
     * @param client The NodeClient used to interact with OpenSearch services and send notifications
     * @param reportDefinitionDetails The complete report definition containing delivery configuration,
     *                               notification channel IDs, message templates, and report metadata
     * @param id The unique identifier of the newly created report instance, used to generate
     *           the report access link and track the notification
     * @param userName The name of the user the delivery runs as, for the logs
     *
     * @see createNotification
     * @see getNotificationConfigInfo
     */
    suspend fun onReportInstanceCreated(
        client: NodeClient,
        reportDefinitionDetails: ReportDefinitionDetails,
        id: String,
        userName: String?
    ) {
        val delivery = reportDefinitionDetails.reportDefinition.delivery ?: return
        for (notificationChannelId in delivery.configIds.filter { it.isNotBlank() }) {
            deliverToChannel(client, notificationChannelId, reportDefinitionDetails, id, userName)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun deliverToChannel(
        client: NodeClient,
        notificationChannelId: String,
        reportDefinitionDetails: ReportDefinitionDetails,
        id: String,
        userName: String?
    ) {
        try {
            val notificationChannel: NotificationConfigInfo? = getNotificationConfigInfo(
                client,
                notificationChannelId
            )
            when {
                notificationChannel == null ->
                    log.error("NotificationConfigInfo with id $notificationChannelId was not found.")
                notificationChannel.notificationConfig.configType !in DELIVERABLE_CONFIG_TYPES ->
                    log.warn(
                        "Report instance $id was not delivered to channel $notificationChannelId: channels of type " +
                            "${notificationChannel.notificationConfig.configType} cannot receive reports."
                    )
                else -> {
                    createNotification(client, notificationChannel, reportDefinitionDetails, id)
                    log.info("Notification with id $id was sent.")
                }
            }
        } catch (e: OpenSearchStatusException) {
            log.warn("Report instance $id was not delivered to channel $notificationChannelId as user [$userName]: ${e.message}")
        } catch (e: Exception) {
            log.error("Report instance $id was not delivered to channel $notificationChannelId as user [$userName]", e)
        }
    }
}

/**
 * Extension function for publishing a notification to a channel in the Notification plugin.
 */
suspend fun NotificationConfigInfo.sendNotificationWithHTML(
    client: Client,
    title: String,
    compiledMessage: String,
    compiledMessageHTML: String?
): String {
    val config = this
    val res: SendNotificationResponse = NotificationsPluginInterface.suspendUntil {
        this.sendNotification(
            (client as NodeClient),
            EventSource(title, config.configId, SeverityType.INFO),
            ChannelMessage(compiledMessage, compiledMessageHTML, null),
            listOf(config.configId),
            it
        )
    }
    validateResponseStatus(res.getStatus(), res.notificationEvent.toString())
    return res.notificationEvent.toString()
}

/**
 * Converts [NotificationsPluginInterface] methods that take a callback into a kotlin suspending function.
 *
 * @param block - a block of code that is passed an [ActionListener] that should be passed to the NotificationsPluginInterface API.
 */
suspend fun <T> NotificationsPluginInterface.suspendUntil(block: NotificationsPluginInterface.(ActionListener<T>) -> Unit): T =
    suspendCoroutine { cont ->
        block(object : ActionListener<T> {
            override fun onResponse(response: T) = cont.resume(response)

            override fun onFailure(e: Exception) = cont.resumeWithException(e)
        })
    }

/**
 * All valid response statuses.
 */
private val VALID_RESPONSE_STATUS = setOf(
    RestStatus.OK.status,
    RestStatus.CREATED.status,
    RestStatus.ACCEPTED.status,
    RestStatus.NON_AUTHORITATIVE_INFORMATION.status,
    RestStatus.NO_CONTENT.status,
    RestStatus.RESET_CONTENT.status,
    RestStatus.PARTIAL_CONTENT.status,
    RestStatus.MULTI_STATUS.status
)

@Throws(OpenSearchStatusException::class)
fun validateResponseStatus(restStatus: RestStatus, responseContent: String) {
    if (!VALID_RESPONSE_STATUS.contains(restStatus.status)) {
        throw OpenSearchStatusException("Failed: $responseContent", restStatus)
    }
}
