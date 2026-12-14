package com.bugsnag.android

import com.bugsnag.android.BugsnagTestUtils.generateConfiguration
import com.bugsnag.android.BugsnagTestUtils.generateEventPayload
import com.bugsnag.android.internal.BackgroundTaskService
import com.bugsnag.android.internal.DeliveryPipeline
import com.bugsnag.android.internal.ImmutableConfig
import com.bugsnag.android.internal.remoteconfig.RemoteConfigState
import com.bugsnag.android.internal.remoteconfig.RemoteConfigStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DeliveryPipelineRemoteConfigTest {

    private lateinit var remoteConfigState: RemoteConfigState
    private lateinit var config: ImmutableConfig
    private val deliveredCount = AtomicInteger()

    @Before
    fun setUp() {
        remoteConfigState = mock(RemoteConfigState::class.java)
        config = BugsnagTestUtils.convert(
            generateConfiguration().apply {
                delivery = object : Delivery {
                    override fun deliver(payload: Session, deliveryParams: DeliveryParams) =
                        DeliveryStatus.DELIVERED

                    override fun deliver(payload: EventPayload, deliveryParams: DeliveryParams): DeliveryStatus {
                        deliveredCount.incrementAndGet()
                        return DeliveryStatus.DELIVERED
                    }
                }
            }
        )
    }

    @Test
    fun errorIsSentBeforeTheRefreshIsScheduled() {
        val deliveredWhenScheduled = AtomicInteger(-1)
        doAnswer {
            deliveredWhenScheduled.set(deliveredCount.get())
            null
        }.`when`(remoteConfigState).scheduleDownloadIfRequired()

        val status = pipeline().deliverEventPayload(generateEventPayload(config))

        assertEquals(DeliveryStatus.DELIVERED, status)
        assertEquals(1, deliveredCount.get())
        assertEquals("the error is sent before the fetch is scheduled", 1, deliveredWhenScheduled.get())
        val order = inOrder(remoteConfigState)
        order.verify(remoteConfigState).peekRemoteConfig()
        order.verify(remoteConfigState).scheduleDownloadIfRequired()
        verify(remoteConfigState, never()).getRemoteConfig(anyLong(), any(TimeUnit::class.java))
        verify(remoteConfigState, never()).getRemoteConfig()
    }

    @Test
    fun sendWhileTheAppIsCrashingUsesTheCachedConfig() {
        val payload = generateEventPayload(config)
        payload.event!!.deliveryStrategy = DeliveryStrategy.STORE_AND_SEND

        pipeline().deliverEventPayload(payload)

        verify(remoteConfigState).peekRemoteConfig()
        verify(remoteConfigState).scheduleDownloadIfRequired()
    }

    @Test
    fun cachedDiscardRulesAreApplied() {
        `when`(remoteConfigState.peekRemoteConfig()).thenReturn(
            RemoteConfig("tag", Date(System.currentTimeMillis() + 60_000), listOf(DiscardRule.All))
        )

        val status = pipeline().deliverEventPayload(generateEventPayload(config))

        assertEquals(DeliveryStatus.DELIVERED, status)
        assertEquals("discarded events must not reach the Delivery", 0, deliveredCount.get())
        verify(remoteConfigState).scheduleDownloadIfRequired()
    }

    @Test
    fun refreshIsTriggeredEvenWhenOnSendDropsTheEvent() {
        val callbackState = CallbackState().apply { addOnSend(OnSendCallback { false }) }

        val status = DeliveryPipeline(callbackState, remoteConfigState, config)
            .deliverEventPayload(generateEventPayload(config))

        assertNull(status)
        assertEquals(0, deliveredCount.get())
        verify(remoteConfigState).scheduleDownloadIfRequired()
    }

    @Test
    fun deliveryContinuesWhenRefreshSchedulingFails() {
        doThrow(IllegalStateException("boom")).`when`(remoteConfigState).scheduleDownloadIfRequired()

        val status = pipeline().deliverEventPayload(generateEventPayload(config))

        assertEquals(DeliveryStatus.DELIVERED, status)
        assertEquals(1, deliveredCount.get())
    }

    // ---- the QA scenario end to end: real state, store, executor and HTTP ----------------------

    @Test
    fun errorAfterExpiryIsSentAndTheFreshRulesApplyToTheNextError() {
        RuleServer(delayMs = 200).use { server ->
            val (pipeline, taskService) = realPipeline(server.url, expiredConfigAfterBackoff = true)
            try {
                val status = pipeline.deliverEventPayload(generateEventPayload(config))

                assertEquals(DeliveryStatus.DELIVERED, status)
                assertEquals("the error that triggers the fetch is sent", 1, deliveredCount.get())
                assertTrue("the fetch is made after it", awaitResponses(server, 1, timeoutMs = 5_000))
                assertTrue("the fresh rules are stored", awaitFreshConfig(pipeline))

                pipeline.deliverEventPayload(generateEventPayload(config))
                assertEquals("the next error is discarded by the fresh rule", 1, deliveredCount.get())
                assertEquals(1, server.requests.get())
            } finally {
                taskService.shutdown()
            }
        }
    }

    @Test
    fun aSlowFetchNeverDelaysTheError() {
        RuleServer(delayMs = 1_500).use { server ->
            val (pipeline, taskService) = realPipeline(server.url, expiredConfigAfterBackoff = true)
            try {
                val startedAt = System.nanoTime()
                pipeline.deliverEventPayload(generateEventPayload(config))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

                assertEquals(1, deliveredCount.get())
                assertTrue("waited ${elapsedMs}ms", elapsedMs < 1_000)
                // let the fetch finish, so no blocked request is left to hold up later tests
                assertTrue(awaitResponses(server, 1, timeoutMs = 5_000))
            } finally {
                taskService.shutdown()
            }
        }
    }

    @Test
    fun storedLaunchCrashIsSentWithoutWaitingForASlowFetch() {
        RuleServer(delayMs = 1_500).use { server ->
            val (pipeline, taskService) = realPipeline(server.url, expiredConfigAfterBackoff = true)
            try {
                // a launch crash re-sent on the next launch, while startup blocks for at most 2s
                val payload = storedPayload(suffix = "startupcrash", errorTypes = setOf(ErrorType.ANDROID))
                val startedAt = System.nanoTime()
                val status = pipeline.deliverEventPayload(payload)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

                assertEquals(DeliveryStatus.DELIVERED, status)
                assertEquals(1, deliveredCount.get())
                assertTrue("waited ${elapsedMs}ms", elapsedMs < 1_000)
                assertTrue("the fetch still follows", awaitResponses(server, 1, timeoutMs = 5_000))
            } finally {
                taskService.shutdown()
            }
        }
    }

    @Test
    fun aDelayedFetchIsNotWaitedFor() {
        RuleServer(delayMs = 0).use { server ->
            val (pipeline, taskService) = realPipeline(server.url, fetchDelayMs = 5_000)
            try {
                val startedAt = System.nanoTime()
                pipeline.deliverEventPayload(generateEventPayload(config))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

                assertEquals(1, deliveredCount.get())
                assertTrue("waited ${elapsedMs}ms", elapsedMs < 1_000)
            } finally {
                taskService.shutdown()
            }
        }
    }

    @Test
    fun noWaitDuringACooldown() {
        RuleServer(delayMs = 0).use { server ->
            val (pipeline, taskService) = realPipeline(
                server.url,
                expiredConfigAfterBackoff = true,
                cooldownActive = true
            )
            try {
                val startedAt = System.nanoTime()
                pipeline.deliverEventPayload(generateEventPayload(config))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

                assertEquals(1, deliveredCount.get())
                assertEquals(0, server.requests.get())
                assertTrue("waited ${elapsedMs}ms", elapsedMs < 1_000)
            } finally {
                taskService.shutdown()
            }
        }
    }

    private fun pipeline() = DeliveryPipeline(CallbackState(), remoteConfigState, config)

    /**
     * An event stored on disk the way EventStore writes it, so the payload knows only its file:
     * [suffix] "startupcrash" marks a launch crash, and [errorTypes] are encoded in the name.
     */
    private fun storedPayload(suffix: String, errorTypes: Set<ErrorType>): EventPayload {
        val dir = Files.createTempDirectory("stored-events").toFile()
        val filename = EventFilenameInfo(
            config.apiKey,
            UUID.randomUUID().toString(),
            System.currentTimeMillis(),
            suffix,
            errorTypes
        ).encode()
        val file = File(dir, filename)
        file.writeBytes(generateEventPayload(config).toByteArray())
        return EventPayload(null, null, file, Notifier(), config)
    }

    private fun awaitResponses(server: RuleServer, expected: Int, timeoutMs: Long) =
        awaitCondition(timeoutMs) { server.responses.get() >= expected }

    private fun awaitFreshConfig(pipeline: DeliveryPipeline, timeoutMs: Long = 5_000) =
        awaitCondition(timeoutMs) { pipeline.remoteConfigState.peekRemoteConfig() != null }

    private fun awaitCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            java.lang.Thread.sleep(10)
        }
        return condition()
    }

    /**
     * A pipeline over a real [RemoteConfigState] whose endpoint is [configUrl]. With
     * [expiredConfigAfterBackoff] the device holds an expired config and a backoff (k=2) that has
     * just ended, the state QA saw; [cooldownActive] keeps that backoff running instead.
     */
    private fun realPipeline(
        configUrl: String,
        expiredConfigAfterBackoff: Boolean = false,
        cooldownActive: Boolean = false,
        fetchDelayMs: Long = 0L
    ): Pair<DeliveryPipeline, BackgroundTaskService> {
        val immutableConfig = BugsnagTestUtils.convert(
            generateConfiguration().apply {
                endpoints = EndpointConfiguration("http://127.0.0.1:1/notify", "http://127.0.0.1:1/sessions", configUrl)
                delivery = config.delivery
            }
        )
        val dir = Files.createTempDirectory("remote-config").toFile()
        val store = RemoteConfigStore(dir, 1)
        if (expiredConfigAfterBackoff) {
            val now = System.currentTimeMillis()
            store.store(RemoteConfig("cached", Date(now - 60_000), emptyList(), 3_600_000L))
            store.setCooldownUntil(if (cooldownActive) now + 600_000 else now - 1_000, 2)
        }
        val taskService = BackgroundTaskService()
        val state = RemoteConfigState(
            store,
            immutableConfig,
            Notifier(),
            taskService,
            fetchDelayMs = { fetchDelayMs }
        )
        return DeliveryPipeline(CallbackState(), state, immutableConfig) to taskService
    }

    /** Answers every config request with 200 and an ALL discard rule, after [delayMs]. */
    private class RuleServer(private val delayMs: Long) : AutoCloseable {
        private val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}/"
        val requests = AtomicInteger()
        val responses = AtomicInteger()

        init {
            java.lang.Thread {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    java.lang.Thread {
                        runCatching {
                            client.use {
                                val input = it.getInputStream().bufferedReader()
                                while (!input.readLine().isNullOrEmpty()) Unit
                                requests.incrementAndGet()
                                java.lang.Thread.sleep(delayMs)
                                val body = """{"discardRules":[{"matchType":"ALL"}]}"""
                                it.getOutputStream().write(
                                    (
                                        "HTTP/1.1 200 OK\r\nETag: fresh\r\nCache-Control: max-age=3600\r\n" +
                                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                        ).toByteArray()
                                )
                                responses.incrementAndGet()
                            }
                        }
                    }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        override fun close() = socket.close()
    }
}
