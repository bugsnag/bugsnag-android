package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.RemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("LargeClass")
class RemoteConfigStoreTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var store: RemoteConfigStore
    private val versionCode = 123

    @Before
    fun setup() {
        store = RemoteConfigStore(tempDir.root, versionCode)
    }

    @Test
    fun basicStoreAndLoad() {
        val config = createValidRemoteConfig("tag1", futureDate(1000))

        store.store(config)
        val loaded = store.load()

        assertEquals(config.configurationTag, loaded?.configurationTag)
        assertEquals(config.configurationExpiry, loaded?.configurationExpiry)
        assertEquals(config.discardRules.size, loaded?.discardRules?.size)
    }

    @Test
    fun lifetimeIsStoredAndLoaded() {
        store.store(RemoteConfig("tag1", futureDate(1000), emptyList(), configurationLifetimeMs = 3_240_000L))

        val loaded = RemoteConfigStore(tempDir.root, versionCode).load()

        assertEquals(3_240_000L, loaded?.configurationLifetimeMs)
    }

    @Test
    fun configStoredWithoutLifetimeLoadsWithUnknownLifetime() {
        // what an older SDK wrote: no configurationLifetime key
        java.io.File(tempDir.root, "core-$versionCode.json").writeText(
            """{"configurationTag":"old","configurationExpiry":"2099-01-01T00:00:00.000Z","discardRules":[]}"""
        )

        val loaded = RemoteConfigStore(tempDir.root, versionCode).currentOrExpired()

        assertEquals("old", loaded?.configurationTag)
        assertNull(loaded?.configurationLifetimeMs)
    }

    @Test
    fun configWhoseExpiryIsFurtherAheadThanItsLifetimeIsExpired() {
        var now = TimeUnit.DAYS.toMillis(1000)
        val clock = RemoteConfigClock { now }
        val lifetime = TimeUnit.HOURS.toMillis(1)
        RemoteConfigStore(tempDir.root, versionCode, clock = clock)
            .store(RemoteConfig("tag", Date(now + lifetime), emptyList(), lifetime))

        // the device clock is set back a year: the expiry now looks a year and an hour away
        now -= TimeUnit.DAYS.toMillis(365)
        val reloaded = RemoteConfigStore(tempDir.root, versionCode, clock = clock)

        assertNull(reloaded.load())
        // still kept, so its ETag is sent on the refresh
        assertEquals("tag", reloaded.currentOrExpired()?.configurationTag)
    }

    @Test
    fun configWithinItsLifetimeIsNotExpired() {
        val now = TimeUnit.DAYS.toMillis(1000)
        val lifetime = TimeUnit.DAYS.toMillis(30)
        val clockedStore = RemoteConfigStore(tempDir.root, versionCode, clock = { now })

        clockedStore.store(RemoteConfig("tag", Date(now + lifetime), emptyList(), lifetime))

        assertEquals("tag", clockedStore.load()?.configurationTag)
    }

    @Test
    fun configKeptUntilTheBackoffEndsIsNotExpired() {
        // a failed 304 keeps a short-lived config's rules until the backoff ends (at most the cap)
        val now = TimeUnit.DAYS.toMillis(1000)
        val clockedStore = RemoteConfigStore(tempDir.root, versionCode, clock = { now })

        clockedStore.store(RemoteConfig("tag", Date(now + RemoteConfigState.BACKOFF_CAP_MS), emptyList(), 60_000L))

        assertEquals("tag", clockedStore.load()?.configurationTag)
    }

    @Test
    fun configWithoutLifetimeFurtherAheadThanTheBackoffCapIsExpired() {
        val now = TimeUnit.DAYS.toMillis(1000)
        val clockedStore = RemoteConfigStore(tempDir.root, versionCode, clock = { now })

        clockedStore.store(RemoteConfig("tag", Date(now + RemoteConfigState.BACKOFF_CAP_MS + 1_000), emptyList()))

        assertNull(clockedStore.load())
    }

    @Test
    fun clearRemovesInMemoryAndDiskState() {
        val config = createValidRemoteConfig("tag1", futureDate(1000))

        store.store(config)
        store.setCooldownUntil(System.currentTimeMillis() + 60_000)
        store.clear()

        assertNull(store.current())
        assertNull(store.load())

        val configFile = File(tempDir.root, "core-$versionCode.json")
        val tempFile = File(tempDir.root, "core-$versionCode.json.new")
        assertFalse(configFile.exists())
        assertFalse(tempFile.exists())
        assertEquals(0L, store.cooldownUntil())
    }

    @Test
    fun cooldownMarkerPersistsAndIsCleared() {
        val cooldownUntil = System.currentTimeMillis() + 60_000
        store.setCooldownUntil(cooldownUntil)

        assertEquals(cooldownUntil, store.cooldownUntil())

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)
        assertEquals(cooldownUntil, reloadedStore.cooldownUntil())

        reloadedStore.clearCooldown()
        assertEquals(0L, reloadedStore.cooldownUntil())
    }

    @Test
    fun cooldownMarkerInSeparateDirSurvivesClearingTheConfigDir() {
        // Android may clear the cache directory (where the config lives) under storage pressure
        val configDir = tempDir.newFolder("cache", "config")
        val cooldownDir = tempDir.newFolder("files", "remote-config")
        val cooldownUntil = System.currentTimeMillis() + 60_000
        RemoteConfigStore(configDir, versionCode, cooldownDir = cooldownDir).apply {
            store(createValidRemoteConfig("tag1", futureDate(60_000)))
            setCooldownUntil(cooldownUntil, 2)
        }

        assertTrue(File(cooldownDir, "core-$versionCode.json.cooldown").exists())
        assertFalse(File(configDir, "core-$versionCode.json.cooldown").exists())

        configDir.deleteRecursively()
        val reloaded = RemoteConfigStore(configDir, versionCode, cooldownDir = cooldownDir)

        assertNull(reloaded.currentOrExpired())
        assertEquals(cooldownUntil, reloaded.cooldownUntil())
        assertEquals(2, reloaded.failureCount())
    }

    @Test
    fun legacyMarkerNextToTheConfigIsMovedToTheCooldownDir() {
        val configDir = tempDir.newFolder("cache", "config")
        val cooldownDir = File(tempDir.root, "files/remote-config") // created on demand
        val cooldownUntil = System.currentTimeMillis() + 60_000
        RemoteConfigStore(configDir, versionCode).setCooldownUntil(cooldownUntil, 3) // older SDK layout

        val upgraded = RemoteConfigStore(configDir, versionCode, cooldownDir = cooldownDir)

        assertEquals(cooldownUntil, upgraded.cooldownUntil())
        assertEquals(3, upgraded.failureCount())
        assertTrue(File(cooldownDir, "core-$versionCode.json.cooldown").exists())
        assertFalse(File(configDir, "core-$versionCode.json.cooldown").exists())
    }

    @Test
    fun sweepAndClearCoverTheCooldownDir() {
        val configDir = tempDir.newFolder("cache", "config")
        val cooldownDir = tempDir.newFolder("files", "remote-config")
        val staleMarker = File(cooldownDir, "core-${versionCode - 1}.json.cooldown").apply { writeText("1\n4") }
        val store = RemoteConfigStore(configDir, versionCode, cooldownDir = cooldownDir)
        store.setCooldownUntil(System.currentTimeMillis() + 60_000, 1)

        store.sweep()
        assertFalse("other versions' markers are swept", staleMarker.exists())
        assertTrue(File(cooldownDir, "core-$versionCode.json.cooldown").exists())

        store.clear()
        assertFalse(File(cooldownDir, "core-$versionCode.json.cooldown").exists())
        assertEquals(0L, RemoteConfigStore(configDir, versionCode, cooldownDir = cooldownDir).cooldownUntil())
    }

    @Test
    fun failureCountPersistsAcrossRestartsAndIsClearedOnSuccess() {
        val cooldownUntil = System.currentTimeMillis() + 60_000
        store.setCooldownUntil(cooldownUntil, 3)
        assertEquals(3, store.failureCount())

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)
        assertEquals(cooldownUntil, reloadedStore.cooldownUntil())
        assertEquals(3, reloadedStore.failureCount())

        reloadedStore.clearCooldown()
        assertEquals(0, reloadedStore.failureCount())
        assertEquals(0, RemoteConfigStore(tempDir.root, versionCode).failureCount())
    }

    @Test
    fun failureCountSurvivesExpiredCooldown() {
        store.setCooldownUntil(System.currentTimeMillis() - 1, 2)

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)
        assertEquals(2, reloadedStore.failureCount())
        reloadedStore.reloadCooldownUntil()
        assertEquals(2, reloadedStore.failureCount())
    }

    @Test
    fun legacyCooldownMarkerImpliesOneFailure() {
        val cooldownUntil = System.currentTimeMillis() + 60_000
        File(tempDir.root, "core-$versionCode.json.cooldown").writeText(cooldownUntil.toString())

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)
        assertEquals(cooldownUntil, reloadedStore.cooldownUntil())
        assertEquals(1, reloadedStore.failureCount())
    }

    @Test
    fun cooldownRemainsActiveInMemoryWhenMarkerCannotBeWritten() {
        val invalidConfigDir = File(tempDir.root, "not-a-directory").apply { createNewFile() }
        val storeWithUnwritableMarker = RemoteConfigStore(invalidConfigDir, versionCode)
        val cooldownUntil = System.currentTimeMillis() + 60_000

        storeWithUnwritableMarker.setCooldownUntil(cooldownUntil)

        assertEquals(cooldownUntil, storeWithUnwritableMarker.cooldownUntil())
    }

    @Test
    fun configFromAnotherScopeIsDeletedAndOneFromTheSameScopeIsKept() {
        RemoteConfigStore(tempDir.root, versionCode, scope = "scope-a")
            .store(createValidRemoteConfig("a", futureDate(60_000)))

        assertEquals("a", RemoteConfigStore(tempDir.root, versionCode, scope = "scope-a").load()?.configurationTag)
        val otherScope = RemoteConfigStore(tempDir.root, versionCode, scope = "scope-b")

        assertNull(otherScope.currentOrExpired())
        assertFalse(File(tempDir.root, "core-$versionCode.json").exists())
    }

    @Test
    fun configWrittenWithoutAScopeIsAcceptedAndStampedOnTheNextWrite() {
        // what an older SDK (or the example app's Lab) wrote
        RemoteConfigStore(tempDir.root, versionCode).store(createValidRemoteConfig("old", futureDate(60_000)))
        val scoped = RemoteConfigStore(tempDir.root, versionCode, scope = "scope-a")

        assertEquals("old", scoped.load()?.configurationTag)

        scoped.store(createValidRemoteConfig("new", futureDate(60_000)))
        val written = File(tempDir.root, "core-$versionCode.json").readText()
        assertTrue(written, written.contains("\"configurationScope\":\"scope-a\""))
        assertNull(RemoteConfigStore(tempDir.root, versionCode, scope = "scope-b").currentOrExpired())
    }

    @Test
    fun cooldownFromAnotherScopeIsDeleted() {
        val until = System.currentTimeMillis() + 60_000
        RemoteConfigStore(tempDir.root, versionCode, scope = "scope-a").setCooldownUntil(until, 3)
        assertEquals(
            listOf("$until", "3", "scope-a"),
            File(tempDir.root, "core-$versionCode.json.cooldown").readLines().take(3)
        )

        assertEquals(until, RemoteConfigStore(tempDir.root, versionCode, scope = "scope-a").cooldownUntil())
        val otherScope = RemoteConfigStore(tempDir.root, versionCode, scope = "scope-b")

        assertEquals(0L, otherScope.cooldownUntil())
        assertEquals(0, otherScope.failureCount())
        assertFalse(File(tempDir.root, "core-$versionCode.json.cooldown").exists())
    }

    @Test
    fun cooldownWrittenWithoutAScopeIsAccepted() {
        val until = System.currentTimeMillis() + 60_000
        File(tempDir.root, "core-$versionCode.json.cooldown").writeText("$until\n2")

        val scoped = RemoteConfigStore(tempDir.root, versionCode, scope = "scope-a")

        assertEquals(until, scoped.cooldownUntil())
        assertEquals(2, scoped.failureCount())
    }

    @Test
    fun scopeChangesWithApiKeyReleaseStageOrEndpointOnly() {
        val base = remoteConfigScope("key-1", "production", "https://config.example.com/")

        assertEquals(base, remoteConfigScope("key-1", "production", "https://config.example.com/"))
        assertEquals(
            "an endpoint already ending in /error-config is the same endpoint",
            base,
            remoteConfigScope("key-1", "production", "https://config.example.com/error-config")
        )
        val others = listOf(
            remoteConfigScope("key-2", "production", "https://config.example.com/"),
            remoteConfigScope("key-1", "beta", "https://config.example.com/"),
            remoteConfigScope("key-1", null, "https://config.example.com/"),
            remoteConfigScope("key-1", "production", "https://other.example.com/")
        )
        others.forEach { assertTrue(it != base) }
        assertEquals(16, base.length)
        assertFalse("the API key is not stored", base.contains("key-1"))
    }

    @Test
    fun expiryAnchorIsSavedAndLoaded() {
        val anchor = TimeAnchor(wallMs = 1_000L, elapsedMs = 2_000L, bootCount = 3)
        store.store(RemoteConfig("tag", futureDate(60_000), emptyList(), 60_000L, expiryAnchor = anchor))

        val loaded = RemoteConfigStore(tempDir.root, versionCode).currentOrExpired()

        assertEquals(anchor, loaded?.expiryAnchor)
    }

    @Test
    fun cooldownIsTimedByUptimeAcrossARestartInTheSameBoot() {
        var wall = TimeUnit.DAYS.toMillis(1000)
        var uptime = TimeUnit.HOURS.toMillis(5)
        var boot = 7
        val clock = object : RemoteConfigClock {
            override fun currentTimeMillis() = wall
            override fun elapsedRealtimeMs() = uptime
            override fun bootCount() = boot
        }
        RemoteConfigStore(tempDir.root, versionCode, clock = clock).setCooldownUntil(wall + 30 * 60_000L, 2)

        // the app restarts 10 min later and the user has moved the date back a day
        uptime += 10 * 60_000L
        wall += 10 * 60_000L - TimeUnit.DAYS.toMillis(1)
        val restarted = RemoteConfigStore(tempDir.root, versionCode, clock = clock)
        assertEquals("20 min left, not a day and 20 min", wall + 20 * 60_000L, restarted.cooldownUntil())
        assertEquals(2, restarted.failureCount())

        // after a reboot (with the date corrected) the saved wall time is used
        boot = 8
        uptime = 60_000L
        wall = TimeUnit.DAYS.toMillis(1000) + 15 * 60_000L
        assertEquals(
            TimeUnit.DAYS.toMillis(1000) + 30 * 60_000L,
            RemoteConfigStore(tempDir.root, versionCode, clock = clock).cooldownUntil()
        )
    }

    @Test
    fun cooldownMarkerIsReplacedWithoutLeavingATempFile() {
        val cooldownUntil = System.currentTimeMillis() + 60_000
        store.setCooldownUntil(cooldownUntil - 1_000, 1)

        store.setCooldownUntil(cooldownUntil, 2)

        assertEquals(
            listOf("$cooldownUntil", "2"),
            File(tempDir.root, "core-$versionCode.json.cooldown").readLines().take(2)
        )
        assertFalse(File(tempDir.root, "core-$versionCode.json.cooldown.new").exists())
    }

    @Test
    fun failedCooldownWriteKeepsThePreviousMarker() {
        val cooldownUntil = System.currentTimeMillis() + 60_000
        store.setCooldownUntil(cooldownUntil, 1)
        // a directory where the temp file should go makes the write fail, like a full disk
        val blocker = File(tempDir.root, "core-$versionCode.json.cooldown.new").apply { mkdirs() }
        File(blocker, "child").createNewFile()

        store.setCooldownUntil(cooldownUntil + 60_000, 2)

        assertEquals(
            listOf("$cooldownUntil", "1"),
            File(tempDir.root, "core-$versionCode.json.cooldown").readLines().take(2)
        )
        assertEquals(1, RemoteConfigStore(tempDir.root, versionCode).also { it.reloadCooldownUntil() }.failureCount())
    }

    @Test
    fun requestMarkerIsKeptBySweepAndRemovedByClear() {
        store.markRequestSent()
        store.sweep()
        assertTrue("an unfinished request survives the startup sweep", store.takeUnfinishedRequest())
        assertFalse("and is only counted once", store.takeUnfinishedRequest())

        store.markRequestSent()
        store.clear()
        assertFalse(store.takeUnfinishedRequest())
    }

    @Test
    fun cooldownTempFileIsKeptBySweep() {
        val tempMarker = File(tempDir.root, "core-$versionCode.json.cooldown.new").apply { writeText("1\n1") }

        store.sweep()

        assertTrue(tempMarker.exists())
    }

    @Test
    fun failedConfigWriteKeepsThePreviousFileAndRemovesTheTempFile() {
        store.store(createValidRemoteConfig("old", futureDate(60_000)))
        val tempFile = File(tempDir.root, "core-$versionCode.json.new")
        // a non-empty directory where the temp file should go makes the write fail, like a full disk
        tempFile.mkdirs()
        File(tempFile, "child").createNewFile()

        store.store(createValidRemoteConfig("new", futureDate(60_000)))

        assertEquals("new", store.current()?.configurationTag)
        assertEquals("old", RemoteConfigStore(tempDir.root, versionCode).load()?.configurationTag)
    }

    @Test
    fun cooldownMarkerBeyondMaximumIsDeleted() {
        val markerFile = File(tempDir.root, "core-$versionCode.json.cooldown")
        markerFile.writeText("9999999999999\n3")

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)

        assertEquals(0L, reloadedStore.cooldownUntil())
        assertEquals(0, reloadedStore.failureCount())
        assertFalse(markerFile.exists())
    }

    @Test
    fun cooldownMarkerAtTheBackoffCapIsKept() {
        val cooldownUntil = System.currentTimeMillis() + RemoteConfigState.BACKOFF_CAP_MS - 1_000
        File(tempDir.root, "core-$versionCode.json.cooldown").writeText(cooldownUntil.toString())

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)

        assertEquals(cooldownUntil, reloadedStore.cooldownUntil())
    }

    @Test
    fun cooldownMarkerBeyondTheBackoffCapIsDeleted() {
        // e.g. a pre-backoff SDK's 24h + up to 2h cooldown: no extra hours are allowed past the cap
        val cooldownUntil = System.currentTimeMillis() + RemoteConfigState.BACKOFF_CAP_MS + 60_000
        val markerFile = File(tempDir.root, "core-$versionCode.json.cooldown")
        markerFile.writeText(cooldownUntil.toString())

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode)

        assertEquals(0L, reloadedStore.cooldownUntil())
        assertFalse(markerFile.exists())
    }

    @Test
    fun cooldownEndsAndKeepsTheFailureCountWhenClockMovesBackwards() {
        var now = TimeUnit.DAYS.toMillis(1000)
        val clock = RemoteConfigClock { now }
        val writer = RemoteConfigStore(tempDir.root, versionCode, clock = clock)
        writer.setCooldownUntil(now + TimeUnit.HOURS.toMillis(24), 2)

        // the device clock jumps back a week, so the marker was saved in the future
        now -= TimeUnit.DAYS.toMillis(7)
        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode, clock = clock)

        assertTrue("ended", reloadedStore.reloadCooldownUntil() <= now)
        assertEquals("kept", 2, reloadedStore.failureCount())
        assertTrue(RemoteConfigStore(tempDir.root, versionCode, clock = clock).cooldownUntil() <= now)
    }

    @Test
    fun cooldownMarkerWithoutAnAnchorBeyondTheMaximumIsDeleted() {
        // markers written before the anchor lines rely on the 24 h guard alone
        val now = TimeUnit.DAYS.toMillis(1000)
        File(tempDir.root, "core-$versionCode.json.cooldown")
            .writeText("${now + TimeUnit.DAYS.toMillis(3)}\n2")

        val reloadedStore = RemoteConfigStore(tempDir.root, versionCode, clock = { now })

        assertEquals(0L, reloadedStore.cooldownUntil())
        assertEquals(0, reloadedStore.failureCount())
        assertFalse(File(tempDir.root, "core-$versionCode.json.cooldown").exists())
    }

    @Test
    fun unreadableCooldownMarkerIsIgnored() {
        File(tempDir.root, "core-$versionCode.json.cooldown").mkdirs()

        assertEquals(0L, store.cooldownUntil())
    }

    @Test
    fun crossProcessLockReloadsConfigAndCooldownPersistedByAnotherStore() {
        val config = createValidRemoteConfig("tag1", futureDate(60_000))
        val cooldownUntil = System.currentTimeMillis() + 60_000
        store.store(config)
        store.setCooldownUntil(cooldownUntil)

        val secondStore = RemoteConfigStore(tempDir.root, versionCode)
        val result = secondStore.withCrossProcessLock {
            Pair(secondStore.reloadCurrentOrExpired(), secondStore.reloadCooldownUntil())
        }

        assertEquals("tag1", result?.first?.configurationTag)
        assertEquals(cooldownUntil, result?.second)
    }

    @Test
    fun crossProcessLockWaitsForAnotherStoreToReleaseIt() {
        val secondStore = RemoteConfigStore(tempDir.root, versionCode)
        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val firstResult = executor.submit<String?> {
                store.withCrossProcessLock {
                    lockAcquired.countDown()
                    releaseLock.await(5, TimeUnit.SECONDS)
                    "first"
                }
            }
            assertTrue(lockAcquired.await(5, TimeUnit.SECONDS))

            val secondResult = executor.submit<String?> {
                secondStore.withCrossProcessLock { "second" }
            }
            assertFalse(secondResult.isDone)

            releaseLock.countDown()
            assertEquals("first", firstResult.get(5, TimeUnit.SECONDS))
            assertEquals("second", secondResult.get(5, TimeUnit.SECONDS))
        } finally {
            releaseLock.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun loadReturnsNullWhenNoConfigStored() {
        assertNull(store.load())
    }

    @Test
    fun loadReturnsNullWhenConfigIsExpired() {
        val expiredConfig = createValidRemoteConfig("expired", pastDate(1000))
        store.store(expiredConfig)

        assertNull(store.load())
    }

    @Test
    fun loadPreservesExpiredConfigOnDisk() {
        val expiredConfig = createValidRemoteConfig("expired", pastDate(1000))
        store.store(expiredConfig)

        // Load should return null for expired config
        assertNull(store.load())

        // Config file should be preserved on disk for revalidation / fallback
        val configFile = File(tempDir.root, "core-$versionCode.json")
        assertTrue(configFile.exists())
        assertEquals("expired", store.currentOrExpired()?.configurationTag)
    }

    @Test
    fun currentReturnsValidUnexpiredConfig() {
        val config = createValidRemoteConfig("valid", futureDate(1000))
        store.store(config)

        val current = store.current()
        assertEquals(config.configurationTag, current?.configurationTag)
    }

    @Test
    fun currentReturnsNullForExpiredConfig() {
        val expiredConfig = createValidRemoteConfig("expired", pastDate(1000))
        store.store(expiredConfig)

        assertNull(store.current())
    }

    @Test
    fun currentOrExpiredReturnsExpiredConfig() {
        val expiredConfig = createValidRemoteConfig("expired", pastDate(1000))
        store.store(expiredConfig)

        val current = store.currentOrExpired()
        assertEquals(expiredConfig.configurationTag, current?.configurationTag)
    }

    @Test
    fun currentOrExpiredReturnsNullWhenNoConfigExists() {
        assertNull(store.currentOrExpired())
    }

    @Test
    fun storeCreatesDirectoryIfItDoesNotExist() {
        val nonExistentDir = File(tempDir.root, "subdir/nested")
        val storeWithNewDir = RemoteConfigStore(nonExistentDir, versionCode)

        val config = createValidRemoteConfig("test", futureDate(1000))
        storeWithNewDir.store(config)

        assertTrue(nonExistentDir.exists())
        assertTrue(nonExistentDir.isDirectory)
    }

    @Test
    fun storeUsesAtomicWritesWithTempFile() {
        val config = createValidRemoteConfig("atomic", futureDate(1000))

        store.store(config)

        val configFile = File(tempDir.root, "core-$versionCode.json")
        val tempFile = File(tempDir.root, "core-$versionCode.json.new")

        assertTrue(configFile.exists())
        assertFalse(tempFile.exists()) // Temp file should be cleaned up
    }

    @Test
    fun loadFromDiskWorksAfterRestartSimulation() {
        val config = createValidRemoteConfig("persistent", futureDate(1000))
        store.store(config)

        // Create new store instance (simulating restart)
        val newStore = RemoteConfigStore(tempDir.root, versionCode)
        val loaded = newStore.load()

        assertEquals(config.configurationTag, loaded?.configurationTag)
        assertEquals(config.configurationExpiry, loaded?.configurationExpiry)
    }

    @Test
    fun loadHandlesCorruptedFileGracefully() {
        // Create a corrupted config file
        val configFile = File(tempDir.root, "core-$versionCode.json")
        tempDir.root.mkdirs()
        configFile.writeText("invalid json content")

        assertNull(store.load())

        // Corrupted file should be deleted
        assertFalse(configFile.exists())
    }

    @Test
    fun loadHandlesMissingFileGracefully() {
        val configFile = File(tempDir.root, "core-$versionCode.json")
        assertFalse(configFile.exists())

        assertNull(store.load())
    }

    @Test
    fun loadHandlesUnreadableFileGracefully() {
        val configFile = File(tempDir.root, "core-$versionCode.json")
        tempDir.root.mkdirs()
        configFile.createNewFile()
        configFile.setReadable(false)

        try {
            assertNull(store.load())
        } finally {
            configFile.setReadable(true) // Cleanup for temp dir deletion
        }
    }

    @Test
    fun sweepRemovesOldVersionFilesButKeepsCurrent() {
        // Create files for different versions
        val oldFile1 = File(tempDir.root, "core-100.json")
        val oldFile2 = File(tempDir.root, "core-200.json")
        val currentFile = File(tempDir.root, "core-$versionCode.json")
        val currentCooldownFile = File(tempDir.root, "core-$versionCode.json.cooldown")

        tempDir.root.mkdirs()
        oldFile1.createNewFile()
        oldFile2.createNewFile()
        currentFile.createNewFile()
        currentCooldownFile.createNewFile()

        store.sweep()

        assertFalse(oldFile1.exists())
        assertFalse(oldFile2.exists())
        assertTrue(currentFile.exists())
        assertTrue(currentCooldownFile.exists())
    }

    @Test
    fun sweepRemovesOldVersionCooldownAndLockButKeepsCurrentTempFile() {
        tempDir.root.mkdirs()
        val oldCooldown = File(tempDir.root, "core-100.json.cooldown").apply { writeText("9999999999999\n4") }
        val oldLock = File(tempDir.root, "core-100.json.lock").apply { createNewFile() }
        val currentTemp = File(tempDir.root, "core-$versionCode.json.new").apply { createNewFile() }
        val currentLock = File(tempDir.root, "core-$versionCode.json.lock").apply { createNewFile() }

        store.sweep()

        assertFalse(oldCooldown.exists())
        assertFalse(oldLock.exists())
        assertTrue(currentTemp.exists())
        assertTrue(currentLock.exists())
    }

    @Test
    fun sweepHandlesEmptyDirectoryGracefully() {
        // Should not throw exception
        store.sweep()
    }

    @Test
    fun sweepHandlesMissingDirectoryGracefully() {
        val nonExistentDir = File(tempDir.root, "missing")
        val storeWithMissingDir = RemoteConfigStore(nonExistentDir, versionCode)

        // Should not throw exception
        storeWithMissingDir.sweep()
    }

    @Test
    fun multipleStoresWithDifferentVersionsUseDifferentFiles() {
        val store1 = RemoteConfigStore(tempDir.root, 100)
        val store2 = RemoteConfigStore(tempDir.root, 200)

        val config1 = createValidRemoteConfig("version100", futureDate(1000))
        val config2 = createValidRemoteConfig("version200", futureDate(1000))

        store1.store(config1)
        store2.store(config2)

        val loaded1 = store1.load()
        val loaded2 = store2.load()

        assertEquals("version100", loaded1?.configurationTag)
        assertEquals("version200", loaded2?.configurationTag)
    }

    @Test
    fun inMemoryCacheTakesPrecedenceOverDisk() {
        val diskConfig = createValidRemoteConfig("disk", futureDate(1000))
        val memoryConfig = createValidRemoteConfig("memory", futureDate(2000))

        // Store to disk first
        store.store(diskConfig)

        // Create new store and load from disk
        val newStore = RemoteConfigStore(tempDir.root, versionCode)
        assertEquals("disk", newStore.load()?.configurationTag)

        // Store different config to memory
        newStore.store(memoryConfig)

        // Should return memory config, not reload from disk
        assertEquals("memory", newStore.load()?.configurationTag)
    }

    @Test
    fun doubleCheckedLockingWorksCorrectly() {
        // This is hard to test deterministically, but we can at least ensure
        // concurrent access doesn't break things
        val config = createValidRemoteConfig("concurrent", futureDate(1000))
        store.store(config)

        // Multiple loads should work
        repeat(10) {
            assertEquals("concurrent", store.load()?.configurationTag)
        }
    }

    @Test
    fun storeHandlesIOExceptionGracefully() {
        // Create a read-only directory to force IO failure
        val readOnlyDir = File(tempDir.root, "readonly")
        readOnlyDir.mkdirs()
        readOnlyDir.setWritable(false)

        val readOnlyStore = RemoteConfigStore(readOnlyDir, versionCode)
        val config = createValidRemoteConfig("test", futureDate(1000))

        try {
            // Should not throw exception
            readOnlyStore.store(config)

            // Config should still be available in memory
            assertEquals("test", readOnlyStore.current()?.configurationTag)
        } finally {
            readOnlyDir.setWritable(true) // Cleanup
        }
    }

    @Test
    fun currentOrExpiredLoadsFromDiskWhenInMemoryIsNull() {
        val config = createValidRemoteConfig("disk", futureDate(1000))

        // Store config with one store instance
        store.store(config)

        // Create new store instance (simulating restart)
        val newStore = RemoteConfigStore(tempDir.root, versionCode)

        // currentOrExpired should load from disk
        val loaded = newStore.currentOrExpired()
        assertEquals("disk", loaded?.configurationTag)
    }

    @Test
    fun currentOrExpiredReturnsExpiredConfigFromDisk() {
        val expiredConfig = createValidRemoteConfig("expired", pastDate(1000))

        // Store expired config
        store.store(expiredConfig)

        // Create new store instance (simulating restart)
        val newStore = RemoteConfigStore(tempDir.root, versionCode)

        // currentOrExpired should return the expired config
        val loaded = newStore.currentOrExpired()
        assertEquals("expired", loaded?.configurationTag)
    }

    @Test
    fun loadDoesNotReturnExpiredConfigFromDisk() {
        val expiredConfig = createValidRemoteConfig("expired", pastDate(1000))

        // Store expired config
        store.store(expiredConfig)

        // Create new store instance (simulating restart)
        val newStore = RemoteConfigStore(tempDir.root, versionCode)

        // load should return null for expired config
        assertNull(newStore.load())

        // But file should remain on disk so currentOrExpired can revalidate
        val configFile = File(tempDir.root, "core-$versionCode.json")
        assertTrue(configFile.exists())
        assertEquals("expired", newStore.currentOrExpired()?.configurationTag)
    }

    @Test
    fun configFileNameIncludesVersionCode() {
        val config = createValidRemoteConfig("test", futureDate(1000))
        store.store(config)

        val expectedFile = File(tempDir.root, "core-$versionCode.json")
        assertTrue(expectedFile.exists())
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

    private fun pastDate(offsetMs: Long): Date {
        return Date(System.currentTimeMillis() - offsetMs)
    }
}
