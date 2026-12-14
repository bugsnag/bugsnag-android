package com.bugsnag.android.ndk

import androidx.test.platform.app.InstrumentationRegistry
import com.bugsnag.android.Logger
import com.bugsnag.android.internal.BackgroundTaskService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Tests the retry loop of NativeBridge.synchronizeState (bsg_synchronize_java_state).
 *
 * synchronizeState reads the Java state without holding the native lock. If a setter such as
 * updateIsLaunching runs during that read, the state read is stale: it is discarded and read
 * again, for up to 3 attempts. If the setters change the state during every attempt, only the
 * fields without a setter are applied, so the stale isLaunching value is never applied.
 *
 * The native test glue (test_sync_state.c) replaces the fetch with [onFetch], which plays the
 * role of the Java state: it toggles isLaunching with the real [NativeBridge.updateIsLaunching]
 * setter during the first [concurrentUpdates] fetches, and returns the value read before the
 * toggle.
 */
internal class NativeSyncStateRetryTest {

    companion object {
        const val APPLIED = 1
        const val APPLIED_EXCEPT_SETTER_OWNED = 2

        init {
            System.loadLibrary("bugsnag-ndk")
            System.loadLibrary("bugsnag-ndk-test")
        }
    }

    /** @return [result, attempts made, fetches made] */
    private external fun synchronize(): IntArray

    private external fun nextEventIsLaunching(): Boolean

    private val bgTaskService = BackgroundTaskService()
    // Bugsnag is not started in this test, so use workers that don't need a Bugsnag client
    private val bridge = NativeBridge(
        bgTaskService,
        object : Logger {},
        reportDeliveryWorkerFactory = {
            object : ReportDeliveryWorker {
                override fun enqueue() = Unit
                override fun shutdown() = Unit
            }
        },
        nativeStateWorkerFactory = {
            object : NativeStateWorker {
                override fun enqueue(task: () -> Unit) = task()
                override fun shutdown() = Unit
            }
        }
    )
    private lateinit var reportDir: File

    /** The number of fetches during which a setter changes the state */
    private var concurrentUpdates = 0

    /** The current Java-side isLaunching value */
    private var javaIsLaunching = true

    @Before
    fun setUp() {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        reportDir = File(cacheDir, "sync-state-test-${UUID.randomUUID()}").apply { mkdirs() }

        // each install creates a fresh native environment
        bridge.install(
            "5d1ec5bd39a74caa1267142706a7fb21",
            reportDir.absolutePath,
            File(reportDir, "last-run-info").absolutePath,
            UUID.randomUUID().toString(),
            0,
            false,
            android.os.Build.VERSION.SDK_INT,
            false,
            0,
            10
        )
        bridge.updateIsLaunching(javaIsLaunching)
    }

    @After
    fun tearDown() {
        bgTaskService.shutdown()
        reportDir.deleteRecursively()
    }

    /** Called by the native fake fetch: returns the app state as read by this fetch */
    @Suppress("unused")
    fun onFetch(fetch: Int): HashMap<String, Any> {
        val readValue = javaIsLaunching
        if (fetch <= concurrentUpdates) {
            // a setter runs after the value was read but before the fetch completes
            javaIsLaunching = !javaIsLaunching
            bridge.updateIsLaunching(javaIsLaunching)
        }
        return hashMapOf("isLaunching" to readValue)
    }

    @Test
    fun appliesOnFirstAttemptWithoutConcurrentUpdates() {
        concurrentUpdates = 0
        val (result, attempts, fetches) = synchronize().toList()

        assertEquals(APPLIED, result)
        assertEquals(1, attempts)
        assertEquals(1, fetches)
        assertTrue(nextEventIsLaunching())
    }

    @Test
    fun retriesAfterConcurrentUpdate() {
        concurrentUpdates = 1
        val (result, attempts, fetches) = synchronize().toList()

        // the first read is discarded, the second (fresh) read is applied
        assertEquals(APPLIED, result)
        assertEquals(2, attempts)
        assertEquals(2, fetches)
        assertFalse(nextEventIsLaunching())
    }

    @Test
    fun appliesFreshStateOnFinalAttempt() {
        concurrentUpdates = 2
        val (result, attempts, fetches) = synchronize().toList()

        // true -> false -> true: the third read is fresh and applied in full
        assertEquals(APPLIED, result)
        assertEquals(3, attempts)
        assertEquals(3, fetches)
        assertTrue(nextEventIsLaunching())
    }

    @Test
    fun keepsSetterValueWhenEveryAttemptIsStale() {
        concurrentUpdates = Int.MAX_VALUE
        val (result, attempts, fetches) = synchronize().toList()

        // gives up after 3 attempts without fetching again
        assertEquals(APPLIED_EXCEPT_SETTER_OWNED, result)
        assertEquals(3, attempts)
        assertEquals(3, fetches)
        // the final read returned isLaunching=true, but the setter has since written false:
        // the stale value must not be applied (or a later crash would count as a launch crash)
        assertFalse(javaIsLaunching)
        assertFalse(nextEventIsLaunching())
    }
}
