/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.reportsscheduler.util

import com.nhaarman.mockitokotlin2.mock
import com.nhaarman.mockitokotlin2.whenever
import org.opensearch.OpenSearchSecurityException
import org.opensearch.OpenSearchStatusException
import org.opensearch.action.ActionRequest
import org.opensearch.action.ActionType
import org.opensearch.action.DocWriteResponse
import org.opensearch.action.get.GetAction
import org.opensearch.action.get.GetRequest
import org.opensearch.action.get.GetResponse
import org.opensearch.action.index.IndexAction
import org.opensearch.action.index.IndexResponse
import org.opensearch.action.update.UpdateAction
import org.opensearch.action.update.UpdateRequest
import org.opensearch.action.update.UpdateResponse
import org.opensearch.common.settings.Settings
import org.opensearch.common.util.concurrent.ThreadContext
import org.opensearch.commons.ConfigConstants.OPENSEARCH_SECURITY_INJECTED_ROLES
import org.opensearch.commons.notifications.action.GetNotificationConfigRequest
import org.opensearch.commons.notifications.action.GetNotificationConfigResponse
import org.opensearch.commons.notifications.action.NotificationsActions.GET_NOTIFICATION_CONFIG_ACTION_TYPE
import org.opensearch.commons.notifications.action.NotificationsActions.SEND_NOTIFICATION_ACTION_TYPE
import org.opensearch.commons.notifications.action.SendNotificationRequest
import org.opensearch.commons.notifications.action.SendNotificationResponse
import org.opensearch.commons.notifications.model.ActiveResponse
import org.opensearch.commons.notifications.model.BaseConfigData
import org.opensearch.commons.notifications.model.ConfigType
import org.opensearch.commons.notifications.model.NotificationConfig
import org.opensearch.commons.notifications.model.NotificationConfigInfo
import org.opensearch.commons.notifications.model.NotificationConfigSearchResult
import org.opensearch.commons.notifications.model.NotificationEvent
import org.opensearch.commons.notifications.model.Slack
import org.opensearch.commons.notifications.model.Webhook
import org.opensearch.core.action.ActionListener
import org.opensearch.core.action.ActionResponse
import org.opensearch.core.common.bytes.BytesArray
import org.opensearch.core.index.shard.ShardId
import org.opensearch.core.rest.RestStatus
import org.opensearch.index.get.GetResult
import org.opensearch.threadpool.ThreadPool
import org.opensearch.transport.client.node.NodeClient
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A [NodeClient] that stands in for the Notifications plugin and for indexing. It answers config reads and
 * sends for these channels:
 * - [SLACK_CHANNEL_ID] and [WEBHOOK_CHANNEL_ID]: messaging channels.
 * - [ACTIVE_RESPONSE_CHANNEL_ID]: an active_response channel.
 * - [FORBIDDEN_CHANNEL_ID]: a config read fails with a security exception, as for a channel the user may not read.
 * - [DENIED_CHANNEL_ID]: the Notifications plugin refuses the config read with a 403, as when it filters channels
 *   by backend roles.
 * Any other id is not found. Every index request succeeds and creates the document [INDEXED_ID]. A get returns
 * the source put in [documents] for its id, and an update of an existing document succeeds.
 *
 * It records every config read with the roles injected at the time, every send request and every update request.
 */
internal class NotificationsClientStub private constructor(val threadContext: ThreadContext) :
    NodeClient(Settings.EMPTY, threadPoolWith(threadContext)) {

    constructor() : this(ThreadContext(Settings.EMPTY))

    companion object {
        const val SLACK_CHANNEL_ID = "slack-channel"
        const val WEBHOOK_CHANNEL_ID = "webhook-channel"
        const val ACTIVE_RESPONSE_CHANNEL_ID = "active-response-channel"
        const val FORBIDDEN_CHANNEL_ID = "forbidden-channel"
        const val DENIED_CHANNEL_ID = "denied-channel"
        const val INDEXED_ID = "instance-id"
        private const val WAIT_MS = 5000L

        private fun threadPoolWith(threadContext: ThreadContext): ThreadPool {
            val threadPool: ThreadPool = mock()
            whenever(threadPool.threadContext).thenReturn(threadContext)
            return threadPool
        }

        private fun channel(id: String, type: ConfigType, data: BaseConfigData): NotificationConfigInfo = NotificationConfigInfo(
            id,
            Instant.ofEpochMilli(1603506908773),
            Instant.ofEpochMilli(1603506908773),
            NotificationConfig(id, "test channel", type, data)
        )
    }

    data class ConfigRead(val channelId: String, val injectedRoles: String?)

    val configReads = CopyOnWriteArrayList<ConfigRead>()
    val sends = CopyOnWriteArrayList<SendNotificationRequest>()
    val documents = mutableMapOf<String, String>()
    val updates = CopyOnWriteArrayList<UpdateRequest>()

    private val channels = mapOf(
        SLACK_CHANNEL_ID to channel(SLACK_CHANNEL_ID, ConfigType.SLACK, Slack("https://hooks.example.com/slack")),
        WEBHOOK_CHANNEL_ID to channel(WEBHOOK_CHANNEL_ID, ConfigType.WEBHOOK, Webhook("https://hooks.example.com/webhook")),
        ACTIVE_RESPONSE_CHANNEL_ID to channel(
            ACTIVE_RESPONSE_CHANNEL_ID,
            ConfigType.ACTIVE_RESPONSE,
            ActiveResponse(type = "stateless", executable = "test-command", location = "defined-agent", agentId = "001")
        )
    )

    /**
     * Waits until [count] notifications were sent, for a delivery running in the background.
     */
    fun awaitSends(count: Int) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (sends.size < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <Request : ActionRequest, Response : ActionResponse> doExecute(
        action: ActionType<Response>,
        request: Request,
        listener: ActionListener<Response>
    ) {
        when (action.name()) {
            GET_NOTIFICATION_CONFIG_ACTION_TYPE.name() ->
                readConfig(request as GetNotificationConfigRequest, listener as ActionListener<GetNotificationConfigResponse>)
            SEND_NOTIFICATION_ACTION_TYPE.name() ->
                send(request as SendNotificationRequest, listener as ActionListener<SendNotificationResponse>)
            IndexAction.NAME -> (listener as ActionListener<IndexResponse>).onResponse(
                IndexResponse(ShardId("test-index", "_na_", 0), INDEXED_ID, 1, 1, 1, true)
            )
            GetAction.NAME -> answerGet(request as GetRequest, listener as ActionListener<GetResponse>)
            UpdateAction.NAME -> answerUpdate(request as UpdateRequest, listener as ActionListener<UpdateResponse>)
            else -> listener.onFailure(UnsupportedOperationException(action.name()))
        }
    }

    private fun readConfig(request: GetNotificationConfigRequest, listener: ActionListener<GetNotificationConfigResponse>) {
        val channelId = request.configIds.single()
        configReads.add(ConfigRead(channelId, threadContext.getTransient(OPENSEARCH_SECURITY_INJECTED_ROLES)))
        val channel = channels[channelId]
        when {
            channelId == FORBIDDEN_CHANNEL_ID -> listener.onFailure(
                OpenSearchSecurityException("no permissions for [cluster:admin/opensearch/notifications/configs/get]", RestStatus.FORBIDDEN)
            )
            channelId == DENIED_CHANNEL_ID -> listener.onFailure(
                OpenSearchStatusException("Permission denied for NotificationConfig $channelId", RestStatus.FORBIDDEN)
            )
            channel == null -> listener.onFailure(OpenSearchStatusException("NotificationConfig $channelId not found", RestStatus.NOT_FOUND))
            else -> listener.onResponse(GetNotificationConfigResponse(NotificationConfigSearchResult(listOf(channel))))
        }
    }

    private fun answerGet(request: GetRequest, listener: ActionListener<GetResponse>) {
        val source = documents[request.id()]
        listener.onResponse(
            GetResponse(
                GetResult(request.index(), request.id(), 1, 1, 1, source != null, source?.let { BytesArray(it) }, mapOf(), mapOf())
            )
        )
    }

    private fun answerUpdate(request: UpdateRequest, listener: ActionListener<UpdateResponse>) {
        updates.add(request)
        listener.onResponse(UpdateResponse(ShardId(request.index(), "_na_", 0), request.id(), 2, 1, 2, DocWriteResponse.Result.UPDATED))
    }

    private fun send(request: SendNotificationRequest, listener: ActionListener<SendNotificationResponse>) {
        sends.add(request)
        listener.onResponse(SendNotificationResponse(NotificationEvent(request.eventSource)))
    }
}
