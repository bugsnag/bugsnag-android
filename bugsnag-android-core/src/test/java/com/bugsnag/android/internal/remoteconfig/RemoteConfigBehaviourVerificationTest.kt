package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.BugsnagTestUtils
import com.bugsnag.android.DiscardRule
import com.bugsnag.android.EndpointConfiguration
import com.bugsnag.android.Logger
import com.bugsnag.android.Notifier
import com.bugsnag.android.RemoteConfig
import com.bugsnag.android.internal.BackgroundTaskService
import com.bugsnag.android.internal.ImmutableConfig
import com.bugsnag.android.internal.TaskType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.`when`
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * End-to-end checks of the remote config behaviour agreed for this branch, run against the real
 * [RemoteConfigState], [RemoteConfigStore] and [RemoteConfigRequest]: real HTTP to a scripted local
 * server, real files on disk, and a clock the test moves. Each test is one QA scenario.
 */
@Suppress("LargeClass", "TooManyFunctions", "MagicNumber")
class RemoteConfigBehaviourVerificationTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var server: ScriptedServer
    private var now = START_MS

    /** The device's uptime and boot count; `null` (the default) means no uptime clock. */
    private var uptime: Long? = null
    private var boot: Int? = null
    private val clock = object : RemoteConfigClock {
        override fun currentTimeMillis() = now
        override fun elapsedRealtimeMs() = uptime
        override fun bootCount() = boot
    }
    private lateinit var configDir: File
    private lateinit var cooldownDir: File
    private var online = true

    @Before
    fun setUp() {
        server = ScriptedServer()
        configDir = tempDir.newFolder("bugsnag", "config")
        cooldownDir = tempDir.newFolder("no_backup")
    }

    @After
    fun tearDown() {
        server.close()
    }

    // ---- 200 responses -------------------------------------------------------------------------

    @Test
    fun firstFetchStoresTheConfigWithMaxAgeAsSent() {
        server.respond(ok(etag = "v1", maxAge = 3600, body = ALL_HANDLED))
        val device = launch()

        device.error()

        val request = server.requests.single()
        assertTrue(request.path, request.path.startsWith("/error-config?osVersion="))
        assertNull("no If-None-Match without a cached config", request.ifNoneMatch)
        val config = device.store.current()!!
        assertEquals("v1", config.configurationTag)
        assertEquals(HOUR, config.configurationLifetimeMs)
        assertEquals(now + HOUR, config.configurationExpiry.time)
        assertEquals(listOf(DiscardRule.AllHandled), device.state.peekRemoteConfig()?.discardRules)
        assertEquals(0, device.store.failureCount())
        assertEquals(0L, device.store.cooldownUntil())
    }

    @Test
    fun noFetchWhileValidEvenJustBeforeExpiryThenOneFetchAfterExpiry() {
        server.respond(ok(etag = "v1", maxAge = 3600))
        val device = launch()
        device.error()

        now += HOUR - 1_000
        repeat(5) { device.error() }
        assertEquals("no early refresh", 1, server.requests.size)

        now += 1_000
        server.respond(ok(etag = "v2", maxAge = 3600))
        device.error()
        assertEquals(2, server.requests.size)
        assertEquals("v1", server.requests.last().ifNoneMatch)
        assertEquals("v2", device.store.current()?.configurationTag)
    }

    @Test
    fun expiredConfigIsNotAppliedButKeptForItsETag() {
        server.respond(ok(etag = "v1", maxAge = 60, body = ALL_HANDLED))
        val device = launch()
        device.error()
        server.respond(status(500))

        now += MINUTE

        assertNull("expired rules are not applied", device.state.peekRemoteConfig())
        device.error()
        assertEquals("v1", server.requests.last().ifNoneMatch)
        assertEquals("v1", device.store.cachedCurrentOrExpired()?.configurationTag)
    }

    @Test
    fun maxAgeZeroOn200IsAFailure() {
        server.respond(ok(etag = "v1", maxAge = 0))
        val device = launch()

        device.error()

        assertBackoff(device, k = 0)
        assertNull(device.store.cachedCurrentOrExpired())
    }

    @Test
    fun maxAgeUnderSixtySecondsGetsSixtySecondsAddedOn200() {
        for ((maxAge, expected) in listOf(1 to 61_000L, 3 to 63_000L, 59 to 119_000L, 60 to 60_000L, 86_400 to DAY)) {
            val device = launch(fresh = true)
            server.respond(ok(etag = "v$maxAge", maxAge = maxAge))

            device.error()

            assertEquals("max-age=$maxAge", expected, device.store.current()?.configurationLifetimeMs)
        }
    }

    @Test
    fun missingMalformedOrNegativeMaxAgeOn200IsAFailure() {
        for (cacheControl in listOf(null, "max-age=abc", "max-age=-5", "no-cache")) {
            val device = launch(fresh = true)
            server.respond(ok(etag = "v1", cacheControl = cacheControl))

            device.error()

            assertBackoff(device, k = 0, label = "Cache-Control=$cacheControl")
            assertNull(device.store.cachedCurrentOrExpired())
        }
    }

    @Test
    fun noETagOn200IsAFailure() {
        server.respond(ok(etag = null, maxAge = 3600, body = ALL_HANDLED))
        val device = launch()

        device.error()

        assertBackoff(device, k = 0)
        assertNull(device.store.cachedCurrentOrExpired())
    }

    @Test
    fun malformedBodyIsAFailureAndTheCachedConfigIsNotReplaced() {
        server.respond(ok(etag = "v1", maxAge = 60, body = ALL_HANDLED))
        val device = launch()
        device.error()
        now += MINUTE
        server.respond(ok(etag = "v2", maxAge = 3600, body = """{"discardRules": ["""))

        device.error()

        assertBackoff(device, k = 0)
        assertEquals("v1", device.store.cachedCurrentOrExpired()?.configurationTag)
    }

    @Test
    fun emptyBodyIsNoRulesWithItsLifetime() {
        server.respond(ok(etag = "v1", maxAge = 1800, body = ""))
        val device = launch()

        device.error()

        val config = device.store.current()!!
        assertTrue(config.discardRules.isEmpty())
        assertEquals(30 * MINUTE, config.configurationLifetimeMs)
        assertEquals(0, device.store.failureCount())
    }

    @Test
    fun veryLongMaxAgeIsUsedAsSentAndHugeOnesDoNotOverflow() {
        server.respond(ok(etag = "v1", maxAge = 30 * 24 * 3600))
        val device = launch()
        device.error()
        assertEquals(30 * DAY, device.store.current()?.configurationLifetimeMs)

        val huge = launch(fresh = true)
        server.respond(ok(etag = "v2", cacheControl = "max-age=9223372036854775807"))
        huge.error()
        val config = huge.store.current()!!
        assertTrue(config.configurationExpiry.time > now)
        assertEquals(Long.MAX_VALUE - now, config.configurationLifetimeMs)
    }

    // ---- 304 responses -------------------------------------------------------------------------

    @Test
    fun http304WithMaxAgeRenewsForExactlyThatLong() {
        val device = cachedThenExpired(maxAge = 7200)
        server.respond(notModified(etag = "v1", maxAge = 3))

        device.error()

        assertEquals("v1", server.requests.last().ifNoneMatch)
        val config = device.store.current()!!
        assertEquals("304 max-age is used as sent (no +60 s)", 3_000L, config.configurationLifetimeMs)
        assertEquals(now + 3_000L, config.configurationExpiry.time)
        assertEquals(listOf(DiscardRule.AllHandled), config.discardRules)
        assertEquals(0, device.store.failureCount())
    }

    @Test
    fun http304WithoutMaxAgeKeepsThePreviousLifetime() {
        val device = cachedThenExpired(maxAge = 7200)
        server.respond(notModified(etag = "v1", maxAge = null))

        device.error()

        assertEquals(2 * HOUR, device.store.current()?.configurationLifetimeMs)
        assertEquals(now + 2 * HOUR, device.store.current()?.configurationExpiry?.time)
    }

    @Test
    fun failed304KeepsTheRulesUntilTheBackoffEndsThenRefetchesWithTheSameETag() {
        val device = cachedThenExpired(maxAge = 3600)
        server.respond(notModified(etag = "v1", maxAge = 0))

        device.error()

        val cooldownUntil = assertBackoff(device, k = 0)
        val kept = device.state.peekRemoteConfig()!!
        assertEquals("v1", kept.configurationTag)
        assertEquals(listOf(DiscardRule.AllHandled), kept.discardRules)
        assertEquals(cooldownUntil, kept.configurationExpiry.time)
        assertEquals(HOUR, kept.configurationLifetimeMs)
        assertTrue(device.logger.contains("HTTP 304 confirmed the cached rules"))

        // errors during the backoff make no request and the rules keep applying
        repeat(3) { device.error() }
        assertEquals(2, server.requests.size)
        assertNotNull(device.state.peekRemoteConfig())

        // kept on disk too, so a restart during the backoff still applies them
        val restarted = launch()
        assertEquals("v1", restarted.state.peekRemoteConfig()?.configurationTag)

        now = cooldownUntil
        server.respond(notModified(etag = "v1", maxAge = 3600))
        restarted.error()
        assertEquals(3, server.requests.size)
        assertEquals("v1", server.requests.last().ifNoneMatch)
        assertEquals(now + HOUR, restarted.store.current()?.configurationExpiry?.time)
        assertEquals(0, restarted.store.failureCount())
    }

    @Test
    fun failed304WithADifferentETagDoesNotKeepTheRules() {
        val device = cachedThenExpired(maxAge = 3600)
        server.respond(notModified(etag = "other", maxAge = 0))

        device.error()

        assertBackoff(device, k = 0)
        assertNull(device.state.peekRemoteConfig())
        assertEquals("v1", device.store.cachedCurrentOrExpired()?.configurationTag)
    }

    @Test
    fun http304WithADifferentETagAndAValidMaxAgeIsAFailure() {
        val device = cachedThenExpired(maxAge = 3600)
        server.respond(notModified(etag = "other", maxAge = 3600))

        device.error()

        assertBackoff(device, k = 0)
        assertNull(device.state.peekRemoteConfig())
    }

    @Test
    fun http304WithNoCachedConfigIsAFailure() {
        server.respond(notModified(etag = "server", maxAge = 3600))
        val device = launch()

        device.error()

        assertNull(server.requests.single().ifNoneMatch)
        assertBackoff(device, k = 0)
        assertNull(device.store.cachedCurrentOrExpired())
    }

    // ---- failures and the jittered backoff -----------------------------------------------------

    @Test
    fun repeatedFailuresFollowTheJitteredScheduleUpToTheCap() {
        server.respond(status(500))
        val device = launch()
        val durations = mutableListOf<Long>()

        for (k in 0..6) {
            device.error()
            val until = assertBackoff(device, k = k)
            durations += until - now
            assertEquals(k + 1, server.requests.size)

            // still in cooldown: errors are not refetched
            now = until - 1
            device.error()
            assertEquals(k + 1, server.requests.size)
            now = until
        }
        println("backoff durations (min): ${durations.map { it / MINUTE }}")
    }

    @Test
    fun http400AndOtherStatusesShareOneBackoff() {
        val device = launch()
        val statuses = listOf(400, 500, 404, 429, 502)
        statuses.forEachIndexed { k, code ->
            server.respond(status(code))
            device.error()
            now = assertBackoff(device, k = k, label = "HTTP $code")
        }
    }

    @Test
    fun retryAfterOnlyLengthensTheWaitAndIsCappedAt24h() {
        val device = launch()

        server.respond(status(503, retryAfter = "7200"))
        device.error()
        assertEquals(now + 2 * HOUR, device.store.cooldownUntil())

        now = device.store.cooldownUntil()
        server.respond(status(503, retryAfter = "60"))
        device.error()
        val k1 = device.store.cooldownUntil() - now
        assertTrue("Retry-After 60 never shortens k=1 (30-60 min): $k1", k1 >= 30 * MINUTE)

        now = device.store.cooldownUntil()
        server.respond(status(400, retryAfter = "999999999"))
        device.error()
        assertEquals(now + DAY, device.store.cooldownUntil())

        now = device.store.cooldownUntil()
        server.respond(status(503, retryAfter = "Wed, 21 Oct 2026 07:28:00 GMT"))
        device.error()
        assertBackoff(device, k = 3, label = "date form of Retry-After is ignored")
    }

    @Test
    fun successResetsTheBackoff() {
        val device = launch()
        server.respond(status(500))
        repeat(3) {
            device.error()
            now = device.store.cooldownUntil()
        }
        assertEquals(3, device.store.failureCount())

        server.respond(ok(etag = "v1", maxAge = 3600))
        device.error()

        assertEquals(0, device.store.failureCount())
        assertEquals(0L, device.store.cooldownUntil())
        assertFalse(File(cooldownDir, "core-1.json.cooldown").exists())

        now += HOUR
        server.respond(status(500))
        device.error()
        assertBackoff(device, k = 0, label = "after a success the next failure is k=0 again")
    }

    @Test
    fun offlineIsSkippedAndNeverCounted() {
        val device = launch()
        online = false

        repeat(5) { device.error() }

        assertTrue(server.requests.isEmpty())
        assertEquals(0, device.store.failureCount())
        assertEquals(0L, device.store.cooldownUntil())
    }

    @Test
    fun connectionRefusedWithoutAResponseWhileOnlineIsAFailure() {
        val device = launch(endpoint = "http://127.0.0.1:1/")

        device.error()

        assertBackoff(device, k = 0)
    }

    // ---- the OS blocks the app's network while the device looks online ---------------------------

    @Test
    fun networkBlockedForTheAppIsAFailureWithJitteredBackoff() {
        val blockedErrors = listOf(
            // mobile data turned off for the app: the device is online, but the socket is refused
            SocketException("socket failed: EACCES (Permission denied)"),
            UnknownHostException("Unable to resolve host: android_getaddrinfo failed: EPERM"),
            SecurityException("Permission denied (missing INTERNET permission?)")
        )
        for (error in blockedErrors) {
            val device = launch(fresh = true)

            failConnections(error) { device.error() }

            // no flat 5 min wait: the request was made and failed, so it backs off like any failure
            assertBackoff(device, k = 0, label = error.toString())
        }
    }

    @Test
    fun networkBlockedAfterAnEarlierBackoffMovesToTheNextStep() {
        server.respond(status(500))
        val device = launch()
        device.error()
        now = assertBackoff(device, k = 0)

        failConnections(SocketException("socket failed: EPERM (Operation not permitted)")) {
            device.error()
        }

        assertBackoff(device, k = 1, label = "a blocked request shares the backoff with a 500")
    }

    @Test
    fun otherConnectionErrorsWhileOnlineAreStillFailures() {
        val errors = listOf(
            UnknownHostException("Unable to resolve host: No address associated with hostname"),
            ConnectException("failed to connect: ECONNREFUSED (Connection refused)"),
            javax.net.ssl.SSLHandshakeException("certificate expired")
        )
        for (error in errors) {
            val device = launch(fresh = true)

            failConnections(error) { device.error() }

            assertBackoff(device, k = 0, label = error.toString())
        }
    }

    @Test
    fun requestNotSentWhileEarlierRequestsAreStuckIsNotAFailure() {
        val device = launch()
        val release = CountDownLatch(1)
        val stuck = CountDownLatch(RemoteConfigRequest.MAX_REQUEST_THREADS)
        try {
            // every request thread is held by an earlier request that never finished
            repeat(RemoteConfigRequest.MAX_REQUEST_THREADS) {
                RemoteConfigRequest.requestExecutor.execute {
                    stuck.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
            assertTrue(stuck.await(5, TimeUnit.SECONDS))

            device.error()

            assertTrue("nothing reached the server", server.requests.isEmpty())
            assertEquals("not a failure", 0, device.store.failureCount())
            assertEquals("no backoff", 0L, device.store.cooldownUntil())
            assertFalse("no unfinished-request marker left", File(cooldownDir, "core-1.json.request").exists())
        } finally {
            release.countDown()
        }
        val idleBy = System.currentTimeMillis() + 5_000
        while (RemoteConfigRequest.requestExecutor.activeCount > 0 && System.currentTimeMillis() < idleBy) {
            Thread.sleep(10)
        }

        // once a thread is free, the next error fetches normally
        server.respond(ok(etag = "v1", maxAge = 3600))
        device.error()
        assertEquals(1, server.requests.size)
        assertEquals(0, device.store.failureCount())
    }

    @Test
    fun connectionLostDuringTheRequestIsAFailure() {
        val device = launch()

        // online when the request is sent, offline by the time it fails
        mockConstruction(URL::class.java) { url, _ ->
            `when`(url.openConnection()).thenAnswer {
                online = false
                throw SocketException("Connection reset")
            }
        }.use { device.error() }

        assertBackoff(device, k = 0, label = "a lost connection is an ordinary failure")
    }

    /** Runs [block] with every connection the config request opens failing with [error]. */
    private fun failConnections(error: Exception, block: () -> Unit) {
        mockConstruction(URL::class.java) { url, _ -> `when`(url.openConnection()).thenThrow(error) }.use {
            block()
        }
    }

    // ---- the app is closed or crashes while a request is waiting for its response (iOS G3) -----

    @Test
    fun aRequestThatNeverFinishedCountsAsOneFailureAtTheNextLaunch() {
        // the request was sent, then the app was killed before the response arrived
        launch().store.markRequestSent()

        val restarted = launch()
        server.respond(ok(etag = "v1", maxAge = 3600, body = ALL_HANDLED))
        restarted.error()

        assertTrue("no request: the backoff starts instead", server.requests.isEmpty())
        val until = assertBackoff(restarted, k = 0)
        assertFalse("counted once", restarted.store.takeUnfinishedRequest())

        now = until
        restarted.error()
        assertEquals(1, server.requests.size)
        assertEquals("v1", restarted.store.current()?.configurationTag)
        assertEquals(0, restarted.store.failureCount())
    }

    @Test
    fun appKilledWhileTheResponseIsOnItsWayCountsAsAFailureAtTheNextLaunch() {
        server.respond(ok(etag = "v1", maxAge = 3600), delayMs = 1_000)
        val device = launch()
        val marker = File(cooldownDir, "core-1.json.request")
        val fetch = java.lang.Thread { device.error() }.apply { start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!marker.exists() && System.nanoTime() < deadline) {
            java.lang.Thread.sleep(10)
        }
        assertTrue("written when the request is sent", marker.exists())
        // the app is killed now: copy what is on disk at this moment
        val onDiskWhenKilled = marker.readBytes()
        fetch.join()
        assertFalse("deleted once the response is saved", marker.exists())

        // the launch after the kill sees the marker it left behind
        configDir.listFiles()?.forEach { it.deleteRecursively() }
        marker.writeBytes(onDiskWhenKilled)
        val restarted = launch()
        restarted.error()
        assertEquals(1, server.requests.size)
        assertBackoff(restarted, k = 0)
    }

    @Test
    fun aRequestThatNeverFinishedDuringABackoffMovesToTheNextStep() {
        server.respond(status(500))
        val device = launch()
        device.error()
        now = assertBackoff(device, k = 0)
        device.store.markRequestSent()

        val restarted = launch()
        restarted.error()

        assertEquals(1, server.requests.size)
        assertBackoff(restarted, k = 1)
    }

    @Test
    fun finishedRequestsLeaveNoMarker() {
        for (response in listOf(ok(etag = "v1", maxAge = 3600), status(500), notModified(etag = "v1", maxAge = 0))) {
            val device = launch(fresh = true)
            server.respond(response)

            device.error()

            assertFalse("${response.status}", device.store.takeUnfinishedRequest())
        }

        val offline = launch(fresh = true)
        online = false
        offline.error()
        assertFalse("nothing sent while offline", offline.store.takeUnfinishedRequest())
    }

    @Test
    fun appClosedDuringTheFirstFetchDelayIsNotAFailure() {
        // nothing is sent during the random delay, so being killed then is not counted (iOS A13)
        launch(taskService = neverRunTaskService()).state.scheduleDownloadIfRequired()

        val restarted = launch()
        server.respond(ok(etag = "v1", maxAge = 3600))
        restarted.error()

        assertEquals(1, server.requests.size)
        assertEquals(0, restarted.store.failureCount())
    }

    @Test
    fun aMarkerFromAnotherScopeIsIgnored() {
        launch(scope = "another-api-key").store.markRequestSent()

        val device = launch()
        server.respond(ok(etag = "v1", maxAge = 3600))
        device.error()

        assertEquals(1, server.requests.size)
        assertEquals(0, device.store.failureCount())
    }

    // ---- persistence: restart, crash, corruption, low disk ------------------------------------

    @Test
    fun configCooldownAndFailureCountSurviveARestart() {
        server.respond(ok(etag = "v1", maxAge = 60, body = ALL_HANDLED))
        launch().error()
        now += MINUTE
        server.respond(status(500))
        val device = launch()
        device.error()
        device.error()
        val until = device.store.cooldownUntil()
        now = until
        device.error()
        val until2 = device.store.cooldownUntil()

        val restarted = launch()

        assertEquals(until2, restarted.store.cooldownUntil())
        assertEquals(2, restarted.store.failureCount())
        assertEquals("v1", restarted.store.cachedCurrentOrExpired()?.configurationTag)
        restarted.error()
        assertEquals("cooldown honoured after restart", 3, server.requests.size)
        assertTrue(until2 > until)
    }

    @Test
    fun cooldownLivesOutsideTheCacheAndSurvivesClearingIt() {
        server.respond(status(500))
        val device = launch()
        device.error()
        val until = device.store.cooldownUntil()

        configDir.deleteRecursively() // "Clear cache"
        configDir.mkdirs()
        val restarted = launch()

        assertEquals(until, restarted.store.cooldownUntil())
        restarted.error()
        assertEquals(1, server.requests.size)
    }

    @Test
    fun corruptConfigFileIsTreatedAsMissing() {
        server.respond(ok(etag = "v1", maxAge = 3600))
        launch().error()
        File(configDir, "core-1.json").writeText("{\"configurationTag\":\"v1\",\"configu")

        val restarted = launch()
        server.respond(ok(etag = "v2", maxAge = 3600))
        restarted.error()

        assertNull("no ETag from a corrupt file", server.requests.last().ifNoneMatch)
        assertEquals("v2", restarted.store.current()?.configurationTag)
    }

    @Test
    fun truncatedCooldownMarkerFailsOpen() {
        File(cooldownDir, "core-1.json.cooldown").writeText("17")
        server.respond(ok(etag = "v1", maxAge = 3600))

        val device = launch()
        device.error()

        assertEquals("a truncated marker is in the past, so the fetch is made", 1, server.requests.size)
        assertEquals(0, device.store.failureCount())
    }

    @Test
    fun emptyCooldownMarkerFailsOpen() {
        File(cooldownDir, "core-1.json.cooldown").writeText("")
        server.respond(ok(etag = "v1", maxAge = 3600))

        val device = launch()
        device.error()

        assertEquals(1, server.requests.size)
    }

    @Test
    fun leftoverTempFilesFromACrashAreIgnored() {
        server.respond(ok(etag = "v1", maxAge = 3600, body = ALL_HANDLED))
        launch().error()
        File(configDir, "core-1.json.new").writeText("{\"configurationTag\":\"half")
        File(cooldownDir, "core-1.json.cooldown.new").writeText("99")

        val restarted = launch()
        restarted.error()

        assertEquals("v1", restarted.state.peekRemoteConfig()?.configurationTag)
        assertEquals(0L, restarted.store.cooldownUntil())
        assertEquals("still valid, so no fetch", 1, server.requests.size)

        // and the next writes replace the leftovers
        now += HOUR
        server.respond(status(500))
        restarted.error()
        assertEquals(1, launch().store.failureCount())
    }

    @Test
    fun fullDiskKeepsThePreviousFilesAndTheNewStateInMemory() {
        server.respond(ok(etag = "v1", maxAge = 60, body = ALL_HANDLED))
        launch().error()
        now += MINUTE
        val device = launch()
        // a non-empty directory where each temp file goes makes every write fail, like a full disk
        blockWrites(File(configDir, "core-1.json.new"))
        blockWrites(File(cooldownDir, "core-1.json.cooldown.new"))

        server.respond(status(500))
        device.error()
        val until = assertBackoff(device, k = 0)
        assertFalse("no marker could be written", File(cooldownDir, "core-1.json.cooldown").exists())
        device.error()
        assertEquals("the in-memory cooldown still applies", 2, server.requests.size)

        now = until
        server.respond(ok(etag = "v2", maxAge = 3600))
        device.error()
        assertEquals("v2", device.store.current()?.configurationTag)
        assertEquals("v1", launch().store.cachedCurrentOrExpired()?.configurationTag)
    }

    @Test
    fun aRestartBeforeTheResponseLosesNothing() {
        // nothing is written while a request is in flight, so a crash then is the same as a restart
        // with the files as they were; the in-flight state is memory only and starts empty
        server.respond(ok(etag = "v1", maxAge = 60, body = ALL_HANDLED))
        launch().error()
        now += MINUTE
        val before = File(configDir, "core-1.json").readText()

        val restarted = launch()
        assertEquals(before, File(configDir, "core-1.json").readText())
        server.respond(ok(etag = "v2", maxAge = 3600))
        restarted.error()

        assertEquals("v1", server.requests.last().ifNoneMatch)
        assertEquals("v2", restarted.store.current()?.configurationTag)
    }

    // ---- device clock --------------------------------------------------------------------------

    @Test
    fun clockSetBackMakesTheConfigExpiredAndItIsRefetchedWithItsETag() {
        server.respond(ok(etag = "v1", maxAge = 3600, body = ALL_HANDLED))
        launch().error()

        now -= 2 * DAY
        val restarted = launch()
        assertNull("2 days + 1h ahead is more than the 1h lifetime", restarted.state.peekRemoteConfig())

        server.respond(notModified(etag = "v1", maxAge = 3600))
        restarted.error()
        assertEquals("v1", server.requests.last().ifNoneMatch)
        assertEquals(now + HOUR, restarted.store.current()?.configurationExpiry?.time)
    }

    @Test
    fun clockSetBackDuringACooldownEndsIt() {
        server.respond(status(500))
        launch().error()

        now -= 2 * DAY
        val restarted = launch()
        server.respond(ok(etag = "v1", maxAge = 3600))
        restarted.error()

        assertEquals(2, server.requests.size)
        assertEquals("v1", restarted.store.current()?.configurationTag)
    }

    @Test
    fun clockSetBackLessThanTheBackoffAfterARebootEndsItAndKeepsTheFailureCount() {
        uptime = HOUR
        boot = 1
        server.respond(status(500))
        val device = launch()
        device.error()
        val wait = assertBackoff(device, k = 0) - now
        now += wait
        uptime = uptime!! + wait
        device.error()
        val until = assertBackoff(device, k = 1)

        // reboot, and the date is set back 1h: the 30-60 min backoff now looks up to 2h away
        boot = 2
        uptime = MINUTE
        now -= HOUR
        val restarted = launch()
        restarted.error()

        assertEquals("the backoff ended: fetched straight away", 3, server.requests.size)
        assertTrue(until - HOUR > now)
        assertBackoff(restarted, k = 2)
    }

    @Test
    fun clockSetBackWithinTheToleranceAfterARebootKeepsTheBackoff() {
        uptime = HOUR
        boot = 1
        server.respond(status(500))
        val device = launch()
        device.error()
        val until = device.store.cooldownUntil()

        boot = 2
        uptime = MINUTE
        now -= 4 * MINUTE
        val restarted = launch()
        restarted.error()

        assertEquals(1, server.requests.size)
        assertEquals(until, restarted.store.cooldownUntil())
        assertEquals(1, restarted.store.failureCount())
    }

    @Test
    fun clockSetBackInTheSameBootDoesNotEndTheBackoff() {
        uptime = HOUR
        boot = 1
        server.respond(status(500))
        val device = launch()
        device.error()
        val remaining = device.store.cooldownUntil() - now

        now -= 2 * DAY
        uptime = uptime!! + MINUTE
        val restarted = launch()
        restarted.error()

        assertEquals("the uptime clock still times it", 1, server.requests.size)
        assertEquals(now + remaining - MINUTE, restarted.store.cooldownUntil())
    }

    @Test
    fun clockMovedForwardExpiresTheConfigEarly() {
        server.respond(ok(etag = "v1", maxAge = 3600))
        launch().error()

        now += 2 * DAY
        val restarted = launch()
        server.respond(notModified(etag = "v1", maxAge = 3600))
        restarted.error()

        assertEquals(2, server.requests.size)
        assertEquals("v1", server.requests.last().ifNoneMatch)
    }

    @Test
    fun withAnUptimeClockChangingTheDateDoesNotChangeWhenTheConfigExpires() {
        uptime = HOUR
        boot = 1
        server.respond(ok(etag = "v1", maxAge = 3600, body = ALL_HANDLED))
        val device = launch()
        device.error()

        // 30 min later the user sets the date back two days: the rules still last 30 more minutes
        now += 30 * MINUTE - 2 * DAY
        uptime = uptime!! + 30 * MINUTE
        val restarted = launch()
        restarted.error()
        assertEquals("v1", restarted.state.peekRemoteConfig()?.configurationTag)
        assertEquals(1, server.requests.size)

        // and they expire after exactly 1h of uptime, not 2 days later
        now += 30 * MINUTE
        uptime = uptime!! + 30 * MINUTE
        assertNull(restarted.state.peekRemoteConfig())
        server.respond(notModified(etag = "v1", maxAge = 3600))
        restarted.error()
        assertEquals(2, server.requests.size)
        assertEquals("v1", server.requests.last().ifNoneMatch)
    }

    @Test
    fun withAnUptimeClockMovingTheDateForwardDoesNotEndTheCooldown() {
        uptime = HOUR
        boot = 1
        server.respond(status(500))
        val device = launch()
        device.error()
        val remaining = device.store.cooldownUntil() - now

        now += 3 * DAY
        uptime = uptime!! + MINUTE
        val restarted = launch()
        restarted.error()

        assertEquals("still in the cooldown", 1, server.requests.size)
        assertEquals(now + remaining - MINUTE, restarted.store.cooldownUntil())
        assertEquals(1, restarted.store.failureCount())
    }

    @Test
    fun afterARebootASmallDateSetBackIsCaught() {
        uptime = HOUR
        boot = 1
        server.respond(ok(etag = "v1", maxAge = 3600, body = ALL_HANDLED))
        launch().error()

        // reboot, and the date is now 2h earlier than at the fetch
        boot = 2
        uptime = MINUTE
        now -= 2 * HOUR
        val restarted = launch()

        assertNull("fetched 2h in the future: the clock was set back", restarted.state.peekRemoteConfig())
        server.respond(notModified(etag = "v1", maxAge = 3600))
        restarted.error()
        assertEquals("v1", server.requests.last().ifNoneMatch)
    }

    // ---- concurrency ---------------------------------------------------------------------------

    @Test
    fun manyErrorsAtOnceMakeOneRequest() {
        server.respond(ok(etag = "v1", maxAge = 3600), delayMs = 500)
        val taskService = BackgroundTaskService()
        try {
            val device = launch(taskService = taskService)
            val start = CountDownLatch(1)
            val threads = (1..20).map {
                Thread {
                    start.await()
                    device.error()
                }.apply { start() }
            }
            start.countDown()
            threads.forEach { it.join() }

            waitUntil { device.store.current() != null }
            assertEquals(1, server.requests.size)
        } finally {
            taskService.shutdown()
        }
    }

    @Test
    fun twoProcessesShareTheConfigAndTheCooldown() {
        server.respond(ok(etag = "v1", maxAge = 3600))
        val main = launch()
        val other = launch() // e.g. a :remote process, loaded before the fetch

        main.error()
        other.error()
        assertEquals("the other process reloads the config under the lock", 1, server.requests.size)
        assertEquals("v1", other.store.current()?.configurationTag)

        now += HOUR
        server.respond(status(500))
        main.error()
        other.error()
        assertEquals("the other process honours the cooldown on disk", 2, server.requests.size)
        assertEquals(1, other.store.failureCount())
    }

    // ---- API key / release stage / endpoint change ---------------------------------------------

    @Test
    fun changingTheApiKeyStartsWithAFreshConfigAndBackoff() {
        server.respond(ok(etag = "project-a", maxAge = 3600, body = ALL_HANDLED))
        launch(scope = "key-a").error()
        now += HOUR
        server.respond(status(500))
        val keyA = launch(scope = "key-a")
        keyA.error()
        assertEquals(1, keyA.store.failureCount())

        // the app now starts with another API key (or release stage, or config endpoint)
        val keyB = launch(scope = "key-b")
        assertNull("project A's rules are not applied", keyB.state.peekRemoteConfig())
        assertEquals("project A's backoff is not carried over", 0L, keyB.store.cooldownUntil())
        server.respond(ok(etag = "project-b", maxAge = 3600))
        keyB.error()

        assertNull("project A's ETag is not sent", server.requests.last().ifNoneMatch)
        assertEquals("project-b", keyB.store.current()?.configurationTag)
        assertEquals(0, keyB.store.failureCount())
    }

    // ---- endpoint ------------------------------------------------------------------------------

    @Test
    fun endpointEndingInErrorConfigIsUsedAsIs() {
        server.respond(ok(etag = "v1", maxAge = 3600))
        launch(endpoint = "${server.url}error-config").error()
        launch(fresh = true, endpoint = server.url).error()

        server.requests.forEach {
            assertTrue(it.path, it.path.startsWith("/error-config?"))
        }
    }

    // ---- harness -------------------------------------------------------------------------------

    private inner class Device(
        val store: RemoteConfigStore,
        val state: RemoteConfigState,
        val logger: CollectingLogger
    ) {
        /**
         * What the delivery pipeline does for every error: the error is checked against the rules
         * already cached, and only then may a refresh be scheduled. Returns those cached rules.
         */
        fun error(): RemoteConfig? {
            val rules = state.peekRemoteConfig()
            state.scheduleDownloadIfRequired()
            return rules
        }
    }

    private fun launch(
        fresh: Boolean = false,
        endpoint: String = server.url,
        taskService: BackgroundTaskService = inlineTaskService(),
        scope: String? = "test-scope"
    ): Device {
        if (fresh) {
            configDir.listFiles()?.forEach { it.deleteRecursively() }
            cooldownDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        val logger = CollectingLogger()
        val endpoints = mock(EndpointConfiguration::class.java)
        `when`(endpoints.configuration).thenReturn(endpoint)
        val config = mock(ImmutableConfig::class.java)
        `when`(config.endpoints).thenReturn(endpoints)
        `when`(config.apiKey).thenReturn(BugsnagTestUtils.TEST_API_KEY)
        `when`(config.logger).thenReturn(logger)
        val notifier = Notifier()
        val store = RemoteConfigStore(configDir, 1, logger, clock, cooldownDir, scope)
        val state = RemoteConfigState(
            store,
            config,
            notifier,
            taskService,
            clock,
            networkAvailable = { online },
            fetchDelayMs = { 0L }
        )
        return Device(store, state, logger)
    }

    /** Runs remote config tasks on the calling thread, so each error's fetch completes in place. */
    private fun inlineTaskService(): BackgroundTaskService {
        val service = mock(BackgroundTaskService::class.java)
        `when`(service.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            FutureTask(it.arguments[1] as Callable<Any?>).apply { run() }
        }
        return service
    }

    /** Accepts remote config tasks and never runs them: the app is killed while they wait. */
    private fun neverRunTaskService(): BackgroundTaskService {
        val service = mock(BackgroundTaskService::class.java)
        `when`(service.submitTask(eq(TaskType.REMOTE_CONFIG), any(Callable::class.java))).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            FutureTask(it.arguments[1] as Callable<Any?>)
        }
        return service
    }

    private fun cachedThenExpired(maxAge: Int): Device {
        server.respond(ok(etag = "v1", maxAge = maxAge, body = ALL_HANDLED))
        val device = launch()
        device.error()
        now += maxAge * 1000L
        assertNull(device.state.peekRemoteConfig())
        return device
    }

    /** Asserts a failure at backoff step [k] and returns the cooldown end. */
    private fun assertBackoff(device: Device, k: Int, label: String = ""): Long {
        val ceiling = RemoteConfigState.backoffCeiling(k)
        val until = device.store.cooldownUntil()
        val wait = until - now
        assertTrue("$label k=$k wait ${wait}ms not in [${ceiling / 2}, $ceiling]", wait in ceiling / 2..ceiling)
        assertEquals("$label failureCount", k + 1, device.store.failureCount())
        val marker = File(cooldownDir, "core-1.json.cooldown")
        if (marker.exists()) {
            val markerLines = marker.readText().lines()
            assertEquals("$label marker on disk", listOf("$until", "${k + 1}"), markerLines.take(2))
        }
        return until
    }

    private fun blockWrites(file: File) {
        file.mkdirs()
        File(file, "blocker").createNewFile()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(20)
        }
    }

    private fun ok(
        etag: String?,
        maxAge: Int? = null,
        cacheControl: String? = maxAge?.let { "max-age=$it" },
        body: String = "{}"
    ) = Response(200, etag, cacheControl, body = body)

    private fun notModified(etag: String?, maxAge: Int?) =
        Response(304, etag, maxAge?.let { "max-age=$it" })

    private fun status(code: Int, retryAfter: String? = null) = Response(code, retryAfter = retryAfter)

    class Response(
        val status: Int,
        val etag: String? = null,
        val cacheControl: String? = null,
        val retryAfter: String? = null,
        val body: String = ""
    )

    class Request(val path: String, val ifNoneMatch: String?)

    /** A local HTTP server that answers every request with the current scripted [Response]. */
    class ScriptedServer {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}/"
        val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())

        @Volatile
        private var response = Response(500)

        @Volatile
        private var delayMs = 0L

        init {
            Thread {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    Thread { handle(client) }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        fun respond(response: Response, delayMs: Long = 0L) {
            this.response = response
            this.delayMs = delayMs
        }

        private fun handle(client: java.net.Socket) = client.use {
            val input = client.getInputStream().bufferedReader()
            val path = input.readLine()?.split(" ")?.getOrNull(1) ?: return@use
            var ifNoneMatch: String? = null
            while (true) {
                val line = input.readLine()
                if (line.isNullOrEmpty()) break
                if (line.startsWith("If-None-Match:", ignoreCase = true)) {
                    ifNoneMatch = line.substringAfter(':').trim()
                }
            }
            requests += Request(path, ifNoneMatch)
            if (delayMs > 0) Thread.sleep(delayMs)
            val r = response
            val body = if (r.status == 200) r.body.toByteArray() else ByteArray(0)
            val head = buildString {
                append("HTTP/1.1 ${r.status} X\r\n")
                r.etag?.let { append("ETag: $it\r\n") }
                r.cacheControl?.let { append("Cache-Control: $it\r\n") }
                r.retryAfter?.let { append("Retry-After: $it\r\n") }
                append("Content-Type: application/json\r\n")
                append("Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
            }
            client.getOutputStream().apply {
                write(head.toByteArray())
                write(body)
                flush()
            }
        }

        fun close() = socket.close()
    }

    class CollectingLogger : Logger {
        val lines: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun e(msg: String) { lines += "E $msg" }
        override fun e(msg: String, throwable: Throwable) { lines += "E $msg" }
        override fun w(msg: String) { lines += "W $msg" }
        override fun w(msg: String, throwable: Throwable) { lines += "W $msg" }
        override fun i(msg: String) { lines += "I $msg" }
        override fun i(msg: String, throwable: Throwable) { lines += "I $msg" }
        override fun d(msg: String) { lines += "D $msg" }
        override fun d(msg: String, throwable: Throwable) { lines += "D $msg" }
        fun contains(text: String) = synchronized(lines) { lines.any { text in it } }
    }

    private companion object {
        const val START_MS = 1_800_000_000_000L
        val MINUTE = TimeUnit.MINUTES.toMillis(1)
        val HOUR = TimeUnit.HOURS.toMillis(1)
        val DAY = TimeUnit.DAYS.toMillis(1)
        const val ALL_HANDLED = """{"discardRules":[{"matchType":"ALL_HANDLED"}]}"""
    }
}
