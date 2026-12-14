package com.bugsnag.android.ndk

import org.junit.Test

/**
 * Verifies the final-retry fallback of NativeBridge.synchronizeState: Java state that may be
 * stale must not overwrite fields that their own setters keep current (isLaunching,
 * inForeground, durationInForeground, version, buildUUID, releaseStage, orientation, context and user), while
 * fields without a setter are still synced. See test_java_state.c.
 *
 * Each setter-owned value below is "stale" and differs from the current value that the native
 * test seeds into the event.
 */
class NativeSyncStateFallbackTest {

    companion object {
        init {
            System.loadLibrary("bugsnag-ndk")
            System.loadLibrary("bugsnag-ndk-test")
        }
    }

    external fun run(
        context: String?,
        app: HashMap<String, Any>,
        device: HashMap<String, Any>,
        user: HashMap<String, Any>
    ): Int

    @Test
    fun testPassesNativeSuite() {
        val app = hashMapOf<String, Any>(
            // setter-owned (stale)
            "isLaunching" to true,
            "inForeground" to true,
            "durationInForeground" to 500L,
            "version" to "1.0.0",
            "buildUUID" to "stale-uuid",
            "releaseStage" to "development",
            // no setter
            "binaryArch" to "arm64-v8a",
            "id" to "com.example.app",
            "type" to "android",
            "versionCode" to 42L,
            "duration" to 1000L,
            "name" to "Example",
            "processName" to "com.example.app",
            "memoryLimit" to 1024L
        )
        val device = hashMapOf<String, Any>(
            // setter-owned (stale)
            "orientation" to "portrait",
            // no setter
            "id" to "device-id",
            "jailbroken" to true,
            "manufacturer" to "Example",
            "model" to "Model X",
            "osVersion" to "14",
            "cpuAbi" to arrayOf("arm64-v8a")
        )
        val user = hashMapOf<String, Any>(
            "id" to "stale-user",
            "name" to "Stale Name",
            "email" to "stale@example.com"
        )
        verifyNativeRun(run("StaleContext", app, device, user))
    }
}
