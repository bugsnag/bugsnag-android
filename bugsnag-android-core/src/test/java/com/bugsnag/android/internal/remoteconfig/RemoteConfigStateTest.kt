package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.BugsnagTestUtils
import com.bugsnag.android.DiscardRule
import com.bugsnag.android.NoopLogger
import com.bugsnag.android.Notifier
import com.bugsnag.android.RemoteConfig
import com.bugsnag.android.internal.BackgroundTaskService
import com.bugsnag.android.internal.ImmutableConfig
import com.bugsnag.android.internal.TaskType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mock
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.mockito.MockitoAnnotations
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

@Suppress("LargeClass")
class RemoteConfigStateTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Mock
    private lateinit var mockStore: RemoteConfigStore

    @Mock
    private lateinit var mockConfig: ImmutableConfig

    @Mock
    private lateinit var mockNotifier: Notifier

    @Mock
    private lateinit var mockBackgroundTaskService: BackgroundTaskService

    @Mock
    private lateinit var mockFuture: Future<RemoteConfig?>

    private lateinit var remoteConfigState: RemoteConfigState

    @Before
    fun setup() {
        MockitoAnnotations.openMocks(this)

        // Mock the endpoints to be non-null (enabled)
        val mockEndpoints = mock(com.bugsnag.android.EndpointConfiguration::class.java)
        `when`(mockEndpoints.configuration).thenReturn("https://config.bugsnag.com")
        `when`(mockConfig.endpoints).thenReturn(mockEndpoints)

        remoteConfigState = RemoteConfigState(mockStore, mockConfig, mockNotifier, mockBackgroundTaskService)
    }

    @Test
    fun getRemoteConfigReturnsInMemoryConfig() {
        // Given - a valid config already in memory that does not need refresh
        val validConfig = createValidRemoteConfig(
            "in-memory",
            futureDate(100000L)
        )
        `when`(mockStore.current()).thenReturn(validConfig)

        // When - getRemoteConfig is called with timeout
        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - should return the in-memory config immediately
        assertEquals("in-memory", result?.configurationTag)

        // Verify store.current() was called but no background task was needed
        verify(mockStore).current()
        verify(mockBackgroundTaskService, never()).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun getRemoteConfigReturnsInMemoryConfigAndSchedulesRefreshWhenExpired() {
        // Given - a config in memory whose expiry has just passed
        val nearExpiryConfig = createValidRemoteConfig("near-expiry", futureDate(-1000))
        `when`(mockStore.current()).thenReturn(nearExpiryConfig)
        `when`(mockStore.currentOrExpired()).thenReturn(nearExpiryConfig)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)

        // When - getRemoteConfig is called
        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - should return the in-memory config immediately
        assertEquals("near-expiry", result?.configurationTag)

        // Verify that a background refresh task was scheduled
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun getRemoteConfigSchedulesUpdateWhenConfigExpired() {
        // Given - no config in memory, but one exists in store that's near expiry
        val nearExpiryConfig = createValidRemoteConfig("near-expiry", futureDate(1000))
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.load()).thenReturn(nearExpiryConfig)

        // Mock background task service to return our future
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        `when`(mockFuture.get(anyLong(), any())).thenReturn(nearExpiryConfig)

        // When - getRemoteConfig is called
        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - should return the config from the background task
        assertEquals("near-expiry", result?.configurationTag)

        // Verify that a background task was submitted
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun getRemoteConfigSchedulesDownloadWhenNoConfigAvailable() {
        // Given - no config available anywhere
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.load()).thenReturn(null)
        `when`(mockStore.currentOrExpired()).thenReturn(null)

        // Mock background task to return null (no config available)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        `when`(mockFuture.get(100L, TimeUnit.MILLISECONDS)).thenReturn(null)

        // When - getRemoteConfig is called
        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - should return null and have attempted to load/download
        assertNull(result)

        // Verify that a background task was submitted for loading/downloading
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun getRemoteConfigReturnsNullWhenIOTakesTooLongAndNoCachedConfig() {
        // Given - no config in memory and store operation takes too long, no fallback available
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.currentOrExpired()).thenReturn(null)

        // Mock background task service to return future that times out
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        `when`(mockFuture.get(anyLong(), any()))
            .thenThrow(TimeoutException("Operation timed out"))

        // When - getRemoteConfig is called with 100ms timeout
        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - should return null due to timeout and no cached fallback
        assertNull(result)

        // Verify that the timeout was respected
        verify(mockFuture).get(100L, TimeUnit.MILLISECONDS)
    }

    @Test
    fun getRemoteConfigDoesNotReturnExpiredFallbackWhenIOTakesTooLong() {
        // Given - store operation takes too long and only an expired cached config exists
        `when`(mockStore.current()).thenReturn(null)

        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        `when`(mockFuture.get(anyLong(), any()))
            .thenThrow(TimeoutException("Operation timed out"))

        // When - getRemoteConfig is called with 100ms timeout
        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - expired rules must not be returned to delivery
        assertNull(result)
    }

    @Test
    fun getRemoteConfigDoesNotReturnExpiredRequestResult() {
        val expiredConfig = createValidRemoteConfig("expired", futureDate(-1000))
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        `when`(mockFuture.get(100L, TimeUnit.MILLISECONDS)).thenReturn(expiredConfig)

        val result = remoteConfigState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        assertNull(result)
    }

    @Test
    fun peekRemoteConfigReturnsOnlyValidConfig() {
        val validConfig = createValidRemoteConfig("valid", futureDate(1000))
        `when`(mockStore.current()).thenReturn(validConfig)

        val result = remoteConfigState.peekRemoteConfig()

        assertEquals("valid", result?.configurationTag)
        verify(mockStore).current()
        verify(mockStore, never()).currentOrExpired()
    }

    @Test
    fun getRemoteConfigReusesInFlightRequest() {
        // Given - the first remote-config request is still running
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.load()).thenReturn(null)
        `when`(mockStore.currentOrExpired()).thenReturn(null)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)

        // When - we ask for remote config twice before the first request finishes
        val firstRequest = remoteConfigState.getRemoteConfig()
        val secondRequest = remoteConfigState.getRemoteConfig()

        // Then - both calls should return the same in-flight request
        assertEquals(firstRequest, secondRequest)
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun getRemoteConfigReturnsNullWhenDisabled() {
        // Given - remote config is disabled (no configuration endpoint)
        val mockEndpoints = mock(com.bugsnag.android.EndpointConfiguration::class.java)
        `when`(mockEndpoints.configuration).thenReturn(null)
        `when`(mockConfig.endpoints).thenReturn(mockEndpoints)

        // a separate service mock, as the enabled state built in setup() has already scheduled a sweep
        val disabledTaskService = mock(BackgroundTaskService::class.java)
        val disabledState = RemoteConfigState(mockStore, mockConfig, mockNotifier, disabledTaskService)

        verify(mockStore).clear()

        // When - getRemoteConfig is called
        val result = disabledState.getRemoteConfig(100L, TimeUnit.MILLISECONDS)

        // Then - should return null immediately
        assertNull(result)

        // Verify no additional interactions with store or background service
        verifyNoMoreInteractions(mockStore)
        verifyNoInteractions(disabledTaskService) // no sweep or fetch when disabled
    }

    @Test
    fun scheduleDownloadIfRequiredRefreshesExpiredConfig() {
        val nearExpiryConfig = createValidRemoteConfig("expired", futureDate(-1000))
        `when`(mockStore.current()).thenReturn(nearExpiryConfig)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)

        remoteConfigState.scheduleDownloadIfRequired()

        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun scheduleDownloadIfRequiredSkipsRequestDuringCooldown() {
        val nearExpiryConfig = createValidRemoteConfig("expired", futureDate(-1000))
        `when`(mockStore.current()).thenReturn(nearExpiryConfig)
        `when`(mockStore.cachedCooldownUntil()).thenReturn(System.currentTimeMillis() + 60_000)

        remoteConfigState.scheduleDownloadIfRequired()

        verify(mockBackgroundTaskService, never()).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun scheduleDownloadIfRequiredRefreshesWhenCooldownMarkerHasExpired() {
        val nearExpiryConfig = createValidRemoteConfig("expired", futureDate(-1000))
        `when`(mockStore.current()).thenReturn(nearExpiryConfig)
        `when`(mockStore.cachedCooldownUntil()).thenReturn(System.currentTimeMillis() - 1)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)

        remoteConfigState.scheduleDownloadIfRequired()

        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun scheduleDownloadIfRequiredDoesNotReadDiskOnCallingThread() {
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.cachedCooldownUntil()).thenReturn(0L)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)

        remoteConfigState.scheduleDownloadIfRequired()

        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
        verify(mockStore, never()).currentOrExpired()
        verify(mockStore, never()).cooldownUntil()
        verify(mockStore, never()).diagnostics()
    }

    @Test
    fun scheduleDownloadIfRequiredSkipsRequestWhenOffline() {
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.cachedCooldownUntil()).thenReturn(0L)
        val offlineState = RemoteConfigState(
            mockStore,
            mockConfig,
            mockNotifier,
            mockBackgroundTaskService,
            networkAvailable = { false }
        )

        offlineState.scheduleDownloadIfRequired()

        verify(mockBackgroundTaskService, never()).submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun requestIsNotSentAndBackoffNotStartedWhenConnectionDropsBeforeRequest() {
        val networkChecks = AtomicInteger()
        // online when scheduled, offline by the time the background task runs
        val (state, store, taskService) = stateWithRealStore { networkChecks.incrementAndGet() == 1 }

        runScheduledDownload(state, taskService)

        assertEquals(0L, store.cooldownUntil())
        assertEquals(0, store.failureCount())
    }

    @Test
    fun lostConnectionDuringTheRequestStartsTheBackoff() {
        val networkChecks = AtomicInteger()
        // online when scheduled and when the request starts, offline once it has failed
        val (state, store, taskService) = stateWithRealStore { networkChecks.incrementAndGet() <= 2 }

        val before = System.currentTimeMillis()
        runScheduledDownload(state, taskService)

        assertEquals("the network is not re-checked after the failure", 2, networkChecks.get())
        assertEquals("a lost connection is an ordinary failure", 1, store.failureCount())
        val base = RemoteConfigState.BACKOFF_BASE_MS
        val until = store.cooldownUntil()
        assertTrue(
            "first backoff step waits between half and all of the base ceiling",
            until >= before + base / 2 && until <= System.currentTimeMillis() + base
        )
    }

    @Test
    fun httpErrorStartsBackoffEvenIfConnectionIsLostAfterwards() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val responder = Thread {
            runCatching {
                server.accept().use { socket ->
                    // read the request headers before answering so the client sees the response
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().write(
                        "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray()
                    )
                    socket.getOutputStream().flush()
                }
            }
        }.apply { start() }
        try {
            val networkChecks = AtomicInteger()
            // online until the response arrives, offline from then on
            val (state, store, taskService) = stateWithRealStore(
                endpoint = "http://127.0.0.1:${server.localPort}/"
            ) { networkChecks.incrementAndGet() <= 2 }

            runScheduledDownload(state, taskService)

            // the service answered, so going offline afterwards does not excuse the failure
            assertTrue(store.cooldownUntil() > System.currentTimeMillis())
            assertEquals(1, store.failureCount())
        } finally {
            server.close()
            responder.join(1000)
        }
    }

    @Test
    fun retryAfterLongerThanBackoffSetsTheCooldown() {
        val server = respondOnce("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 7200\r\n")
        try {
            val (state, store, taskService) = stateWithRealStore(
                endpoint = "http://127.0.0.1:${server.localPort}/"
            ) { true }
            val startedAt = System.currentTimeMillis()

            runScheduledDownload(state, taskService)

            // k=0 backoff is at most 15 min, so the server's 2 h wins
            val cooldownMs = store.cooldownUntil() - startedAt
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs >= TimeUnit.HOURS.toMillis(2) - 5_000)
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs <= TimeUnit.HOURS.toMillis(2) + 5_000)
            assertEquals(1, store.failureCount())
        } finally {
            server.close()
        }
    }

    @Test
    fun maxAgeZeroStartsTheJitteredBackoff() {
        val server = respondOnce("HTTP/1.1 200 OK\r\nETag: zero\r\nCache-Control: max-age=0\r\n")
        try {
            val (state, store, taskService) = stateWithRealStore(
                endpoint = "http://127.0.0.1:${server.localPort}/"
            ) { true }
            val startedAt = System.currentTimeMillis()

            runScheduledDownload(state, taskService)

            // k=0: 7.5-15 min, and nothing is stored
            val cooldownMs = store.cooldownUntil() - startedAt
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs >= TimeUnit.MINUTES.toMillis(15) / 2 - 5_000)
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs <= TimeUnit.MINUTES.toMillis(15) + 5_000)
            assertEquals(1, store.failureCount())
            assertNull(store.cachedCurrentOrExpired())
        } finally {
            server.close()
        }
    }

    @Test
    fun http304WithNoCachedConfigStartsTheJitteredBackoff() {
        val server = respondOnce("HTTP/1.1 304 Not Modified\r\nETag: server-etag\r\nCache-Control: max-age=3600\r\n")
        try {
            val (state, store, taskService) = stateWithRealStore(
                endpoint = "http://127.0.0.1:${server.localPort}/"
            ) { true }
            val startedAt = System.currentTimeMillis()

            runScheduledDownload(state, taskService)

            // nothing to renew: a failure with the k=0 jittered wait (7.5-15 min), and nothing stored
            val cooldownMs = store.cooldownUntil() - startedAt
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs >= TimeUnit.MINUTES.toMillis(15) / 2 - 5_000)
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs <= TimeUnit.MINUTES.toMillis(15) + 5_000)
            assertEquals(1, store.failureCount())
            assertNull(store.cachedCurrentOrExpired())
        } finally {
            server.close()
        }
    }

    @Test
    fun failed304KeepsTheCachedRulesUntilTheBackoffEnds() {
        val server = respondOnce("HTTP/1.1 304 Not Modified\r\nETag: cached\r\nCache-Control: max-age=0\r\n")
        try {
            val (state, store, taskService) = stateWithRealStore(
                endpoint = "http://127.0.0.1:${server.localPort}/"
            ) { true }
            val expired = RemoteConfig(
                "cached",
                Date(System.currentTimeMillis() - 1_000),
                listOf(DiscardRule.AllHandled),
                3_600_000L
            )
            store.store(expired)
            val startedAt = System.currentTimeMillis()

            runScheduledDownload(state, taskService)

            // the 304 failed: k=0 jittered wait (7.5-15 min) ...
            val cooldownUntil = store.cooldownUntil()
            val cooldownMs = cooldownUntil - startedAt
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs >= TimeUnit.MINUTES.toMillis(15) / 2 - 5_000)
            assertTrue("cooldown was ${cooldownMs}ms", cooldownMs <= TimeUnit.MINUTES.toMillis(15) + 5_000)
            assertEquals(1, store.failureCount())
            // ... but the server confirmed the rules, so they keep applying until the backoff ends
            val kept = store.current()
            assertEquals("cached", kept?.configurationTag)
            assertEquals(listOf(DiscardRule.AllHandled), kept?.discardRules)
            assertEquals(cooldownUntil, kept?.configurationExpiry?.time)
            assertEquals(3_600_000L, kept?.configurationLifetimeMs)
            // and they are on disk for the next launch
            assertEquals(cooldownUntil, store.reloadCurrentOrExpired()?.configurationExpiry?.time)
        } finally {
            server.close()
        }
    }

    @Test
    fun failed304WithADifferentETagDoesNotKeepTheCachedRules() {
        val server = respondOnce("HTTP/1.1 304 Not Modified\r\nETag: other\r\nCache-Control: max-age=0\r\n")
        try {
            val (state, store, taskService) = stateWithRealStore(
                endpoint = "http://127.0.0.1:${server.localPort}/"
            ) { true }
            val expired = RemoteConfig("cached", Date(System.currentTimeMillis() - 1_000), emptyList(), 3_600_000L)
            store.store(expired)

            runScheduledDownload(state, taskService)

            assertEquals(1, store.failureCount())
            assertNull(store.current())
            assertEquals("cached", store.cachedCurrentOrExpired()?.configurationTag)
        } finally {
            server.close()
        }
    }

    @Test
    fun computeCooldownUsesRetryAfterWhenLongerThanBackoff() {
        val cooldown = RemoteConfigState.computeCooldown(0, jitterMs = 0L, nowMs = 1_000L, retryAfterMs = 3_600_000L)

        assertEquals(3_600_000L, cooldown.durationMs)
        assertEquals(3_601_000L, cooldown.cooldownUntilMs)
    }

    @Test
    fun computeCooldownKeepsBackoffWhenRetryAfterIsShorter() {
        // k=2: ceiling 4 h, so the wait is at least 2 h; a 60 s Retry-After cannot shorten it
        val cooldown = RemoteConfigState.computeCooldown(2, jitterMs = 0L, nowMs = 0L, retryAfterMs = 60_000L)

        assertEquals(TimeUnit.HOURS.toMillis(2), cooldown.durationMs)
    }

    @Test
    fun computeCooldownCapsRetryAfterAtTheBackoffCap() {
        val cooldown = RemoteConfigState.computeCooldown(
            0,
            jitterMs = 0L,
            nowMs = 0L,
            retryAfterMs = TimeUnit.HOURS.toMillis(48)
        )

        assertEquals(RemoteConfigState.BACKOFF_CAP_MS, cooldown.durationMs)
    }

    /** A local server that answers one request with [statusAndHeaders] and an empty body. */
    private fun respondOnce(statusAndHeaders: String): ServerSocket {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        Thread {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().write(
                        "${statusAndHeaders}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                    )
                    socket.getOutputStream().flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        return server
    }

    @Test
    fun failedRequestStartsBackoffWhenOnline() {
        val (state, store, taskService) = stateWithRealStore { true }

        runScheduledDownload(state, taskService)

        assertTrue(store.cooldownUntil() > System.currentTimeMillis())
        assertEquals(1, store.failureCount())
    }

    /**
     * A state backed by a real store. By default its requests go to a closed local port so they
     * fail straight away without leaving the machine.
     */
    private fun stateWithRealStore(
        endpoint: String = "http://127.0.0.1:1/",
        configDir: java.io.File = tempDir.newFolder(),
        networkAvailable: () -> Boolean
    ): Triple<RemoteConfigState, RemoteConfigStore, BackgroundTaskService> {
        val endpoints = mock(com.bugsnag.android.EndpointConfiguration::class.java)
        `when`(endpoints.configuration).thenReturn(endpoint)
        val config = mock(ImmutableConfig::class.java)
        `when`(config.endpoints).thenReturn(endpoints)
        `when`(config.apiKey).thenReturn(BugsnagTestUtils.TEST_API_KEY)
        `when`(config.logger).thenReturn(NoopLogger)
        `when`(mockNotifier.name).thenReturn("Android Bugsnag Notifier")
        `when`(mockNotifier.version).thenReturn("0.0.0")

        val store = RemoteConfigStore(configDir, 1, NoopLogger, cooldownDir = configDir)
        val taskService = mock(BackgroundTaskService::class.java)
        `when`(taskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        val state = RemoteConfigState(
            store,
            config,
            mockNotifier,
            taskService,
            networkAvailable = networkAvailable,
            fetchDelayMs = { 0L }
        )
        return Triple(state, store, taskService)
    }

    @Suppress("UNCHECKED_CAST")
    private fun runScheduledDownload(state: RemoteConfigState, taskService: BackgroundTaskService) {
        state.scheduleDownloadIfRequired()
        val task = ArgumentCaptor.forClass(Callable::class.java)
        verify(taskService).submitTask(eq(TaskType.REMOTE_CONFIG), task.capture())
        (task.value as Callable<RemoteConfig?>).call()
    }

    @Test
    fun fetchIsDelayedBeforeItIsSent() {
        val delays = AtomicInteger()
        val state = stateForDelayedFetch(delayMs = 200L, delays = delays)

        val startedAt = System.nanoTime()
        runScheduledDownload(state, mockBackgroundTaskService)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertEquals(1, delays.get())
        assertTrue("fetch should wait for the delay, took ${elapsedMs}ms", elapsedMs >= 200L)
        // the fetch itself still happens once the delay is over
        verify(mockStore).withCrossProcessLock<RemoteConfig?>(any())
    }

    @Test
    fun refreshOfAnExpiredConfigIsAlsoDelayed() {
        val delays = AtomicInteger()
        `when`(mockStore.cachedCurrentOrExpired()).thenReturn(createValidRemoteConfig("expired", Date(0)))
        val state = stateForDelayedFetch(delayMs = 5_000L, delays = delays)

        state.scheduleDownloadIfRequired()

        assertEquals(1, delays.get())
    }

    @Test
    fun fetchAfterEarlierFailuresIsAlsoDelayed() {
        val delays = AtomicInteger()
        `when`(mockStore.failureCount()).thenReturn(1)
        val state = stateForDelayedFetch(delayMs = 5_000L, delays = delays)

        state.scheduleDownloadIfRequired()

        assertEquals(1, delays.get())
    }

    @Test
    fun fetchDelayIsCappedAtTheJitterMaximum() {
        val state = stateForDelayedFetch(delayMs = Long.MAX_VALUE, delays = AtomicInteger())
        state.scheduleDownloadIfRequired()
        val task = ArgumentCaptor.forClass(Callable::class.java)
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), task.capture())

        // a capped delay still waits (it is interrupted here), an uncapped one would overflow
        val worker = Thread { runCatching { task.value.call() } }
        worker.start()
        Thread.sleep(100)
        assertTrue("worker should be waiting out the delay", worker.isAlive)
        worker.interrupt()
        worker.join(2_000)
        verify(mockStore, never()).withCrossProcessLock<RemoteConfig?>(any())
    }

    @Test
    fun interruptedFetchDelaySkipsTheFetch() {
        val state = stateForDelayedFetch(delayMs = 5_000L, delays = AtomicInteger())
        state.scheduleDownloadIfRequired()
        val task = ArgumentCaptor.forClass(Callable::class.java)
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), task.capture())

        // the SDK shutting down interrupts the remote config thread while it waits
        val worker = Thread { runCatching { task.value.call() } }
        worker.start()
        Thread.sleep(100)
        worker.interrupt()
        worker.join(2_000)

        assertTrue("worker should stop waiting when interrupted", !worker.isAlive)
        verify(mockStore, never()).withCrossProcessLock<RemoteConfig?>(any())
    }

    @Test
    fun testHarnessOverrideReplacesTheRandomDelay() {
        val delays = AtomicInteger()
        RemoteConfigState.fetchDelayOverrideMs = 0L
        try {
            val state = stateForDelayedFetch(delayMs = 5_000L, delays = delays)

            val startedAt = System.nanoTime()
            runScheduledDownload(state, mockBackgroundTaskService)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertEquals("the random delay is not used", 0, delays.get())
            assertTrue("fetch should start at once, took ${elapsedMs}ms", elapsedMs < 1_000L)
            verify(mockStore).withCrossProcessLock<RemoteConfig?>(any())
        } finally {
            RemoteConfigState.fetchDelayOverrideMs = null
        }
    }

    @Test
    fun fetchDelayIsAtMostSixtySeconds() {
        assertEquals(TimeUnit.SECONDS.toMillis(60), RemoteConfigState.FETCH_JITTER_MAX_MS)
    }

    /** A device with no valid config whose fetch delay is [delayMs]. */
    private fun stateForDelayedFetch(delayMs: Long, delays: AtomicInteger): RemoteConfigState {
        `when`(mockStore.current()).thenReturn(null)
        `when`(mockStore.cachedCooldownUntil()).thenReturn(0L)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)
        return RemoteConfigState(
            mockStore,
            mockConfig,
            mockNotifier,
            mockBackgroundTaskService,
            fetchDelayMs = {
                delays.incrementAndGet()
                delayMs
            }
        )
    }

    @Test
    fun validConfigIsNotRefreshedEvenJustBeforeItExpires() {
        // no early refresh window: one second before expiry is still valid
        assertFetchScheduled(false, lifetimeMs = TimeUnit.HOURS.toMillis(24), remainingMs = 1_000L)
    }

    @Test
    fun shortLivedConfigIsNotRefreshedBeforeItExpires() {
        assertFetchScheduled(false, lifetimeMs = TimeUnit.MINUTES.toMillis(30), remainingMs = 1_000L)
    }

    @Test
    fun configWithUnknownLifetimeIsNotRefreshedBeforeItExpires() {
        assertFetchScheduled(false, lifetimeMs = null, remainingMs = TimeUnit.MINUTES.toMillis(50))
    }

    @Test
    fun configIsRefreshedOnceItHasExpired() {
        assertFetchScheduled(true, lifetimeMs = TimeUnit.HOURS.toMillis(24), remainingMs = -1_000L)
    }

    private fun assertFetchScheduled(expected: Boolean, lifetimeMs: Long?, remainingMs: Long) {
        val config = RemoteConfig("tag", futureDate(remainingMs), emptyList(), lifetimeMs)
        `when`(mockStore.current()).thenReturn(config)
        `when`(mockStore.cachedCooldownUntil()).thenReturn(0L)
        `when`(mockStore.cachedCurrentOrExpired()).thenReturn(config)
        `when`(mockBackgroundTaskService.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java)))
            .thenReturn(mockFuture)

        remoteConfigState.scheduleDownloadIfRequired()

        val times = if (expected) 1 else 0
        verify(mockBackgroundTaskService, org.mockito.Mockito.times(times))
            .submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))
    }

    @Test
    fun sweepsStaleVersionsInBackgroundAtStartup() {
        val runnable = ArgumentCaptor.forClass(Runnable::class.java)
        verify(mockBackgroundTaskService).submitTask(eq(TaskType.REMOTE_CONFIG), runnable.capture())
        verify(mockStore, never()).sweep()

        runnable.value.run()

        verify(mockStore).sweep()
    }

    @Test
    fun backoffCeilingGrowsExponentiallyUpToCap() {
        val minutes = TimeUnit.MINUTES::toMillis
        assertEquals(minutes(15), RemoteConfigState.backoffCeiling(0))
        assertEquals(minutes(60), RemoteConfigState.backoffCeiling(1))
        assertEquals(minutes(240), RemoteConfigState.backoffCeiling(2))
        assertEquals(minutes(960), RemoteConfigState.backoffCeiling(3))
        assertEquals(TimeUnit.HOURS.toMillis(24), RemoteConfigState.backoffCeiling(4))
        assertEquals(TimeUnit.HOURS.toMillis(24), RemoteConfigState.backoffCeiling(5))
        assertEquals(TimeUnit.HOURS.toMillis(24), RemoteConfigState.backoffCeiling(Int.MAX_VALUE))
        assertEquals(minutes(15), RemoteConfigState.backoffCeiling(-1))
    }

    @Test
    fun computeCooldownAppliesEqualJitter() {
        val nowMs = 1234L
        val ceilingMs = TimeUnit.MINUTES.toMillis(60)

        val floor = RemoteConfigState.computeCooldown(failureIndex = 1, jitterMs = 0L, nowMs = nowMs)
        assertEquals(ceilingMs, floor.ceilingMs)
        assertEquals(ceilingMs / 2, floor.durationMs)
        assertEquals(nowMs + ceilingMs / 2, floor.cooldownUntilMs)

        val ceiling = RemoteConfigState.computeCooldown(failureIndex = 1, jitterMs = ceilingMs, nowMs = nowMs)
        assertEquals(ceilingMs, ceiling.durationMs)
        assertEquals(nowMs + ceilingMs, ceiling.cooldownUntilMs)
    }

    @Test
    fun computeCooldownRandomWaitStaysWithinFleetWindow() {
        for (k in 0..6) {
            val ceilingMs = RemoteConfigState.backoffCeiling(k)
            repeat(200) {
                val wait = RemoteConfigState.computeCooldown(k, nowMs = 0L).durationMs
                assertTrue("k=$k wait=$wait", wait >= ceilingMs / 2 && wait <= ceilingMs)
            }
        }
    }

    private fun createValidRemoteConfig(tag: String, expiry: Date): RemoteConfig {
        return RemoteConfig(
            configurationTag = tag,
            configurationExpiry = expiry,
            discardRules = emptyList()
        )
    }

    private fun futureDate(offsetMs: Long): Date {
        return Date(System.currentTimeMillis() + offsetMs)
    }
}
