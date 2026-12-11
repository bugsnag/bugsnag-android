package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.Logger
import com.bugsnag.android.NoopLogger
import com.bugsnag.android.Notifier
import com.bugsnag.android.RemoteConfig
import com.bugsnag.android.internal.BackgroundTaskService
import com.bugsnag.android.internal.ImmutableConfig
import com.bugsnag.android.internal.TaskType
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@Suppress("LongParameterList", "TooManyFunctions")
internal class RemoteConfigState(
    private val store: RemoteConfigStore,
    private val config: ImmutableConfig,
    private val notifier: Notifier,
    private val backgroundTaskService: BackgroundTaskService,
    private val clock: RemoteConfigClock = RemoteConfigClock.SYSTEM,
    /** Resolved lazily on the request thread, as loading the device ID may touch disk. */
    private val deviceIdProvider: () -> String? = { null },
    /**
     * Whether the device currently has a network connection. A fetch made while offline cannot
     * reach the config service, so it is skipped rather than counted as a failure: counting it
     * would push the backoff towards 24h and leave the config stale once the device is back online.
     */
    networkAvailable: () -> Boolean = { true },
    /**
     * How long a fetch waits before it is sent. Fetches are triggered by errors, and many devices
     * can hit the same error at the same moment (a release, or a crash that affects everyone), so
     * a random delay of up to [FETCH_JITTER_MAX_MS] spreads their requests out instead of sending
     * them all at once.
     */
    private val fetchDelayMs: () -> Long = { Random.Default.nextLong(0L, FETCH_JITTER_MAX_MS + 1) },
) {
    /** Unknown connectivity counts as available, matching DefaultDelivery. */
    private val isNetworkAvailable: () -> Boolean = { runCatching(networkAvailable).getOrDefault(true) }

    private val logger: Logger = runCatching { config.logger }.getOrNull() ?: NoopLogger
    private val enabled: Boolean = config.endpoints.configuration != null
    private val requestLock = Any()
    @Volatile
    private var inFlightRequest: Future<RemoteConfig?>? = null

    init {
        if (!enabled) {
            logger.d("Remote config is disabled; clearing any cached values")
            store.clear()
        } else {
            scheduleSweep()
        }
    }

    /** Purges other app versions' cached config off the calling (startup) thread. */
    private fun scheduleSweep() {
        try {
            backgroundTaskService.submitTask(
                TaskType.REMOTE_CONFIG,
                Runnable {
                    try {
                        store.sweep()
                    } catch (ex: Exception) {
                        logger.w("Failed to sweep stale remote config files", ex)
                    }
                }
            )
        } catch (ex: Exception) {
            logger.w("Failed to schedule remote config sweep", ex)
        }
    }

    fun scheduleDownloadIfRequired() {
        if (!enabled) {
            logger.d("Skipping remote config download because the configuration endpoint is disabled")
            return
        }

        val currentConfig = store.current()
        logState("scheduleDownloadIfRequired", currentConfig)
        if (isCachedCooldownActive()) {
            logger.d("Skipping remote config download because cooldown is active ${cooldownDescription()}")
            return
        }
        // A config is only refreshed once it has expired: there is no early refresh window
        if (currentConfig != null && !shouldRefresh(currentConfig)) {
            logger.d(
                "Remote config is already available and still valid; skipping download " +
                    "tag=${currentConfig.configurationTag ?: "<null>"} expiry=${currentConfig.configurationExpiry.time}"
            )
            return
        }

        if (currentConfig != null) {
            logger.i(
                "Remote config has expired; scheduling refresh " +
                    "tag=${currentConfig.configurationTag ?: "<null>"} expiry=${currentConfig.configurationExpiry.time}"
            )
        } else {
            logger.i("No remote config available; scheduling initial download")
        }

        val skipReason = when {
            !isNetworkAvailable() -> "there is no network connection"
            currentInFlightRequest() != null -> "a request is already in flight"
            else -> null
        }
        if (skipReason != null) {
            logger.d("Skipping remote config download because $skipReason")
            return
        }

        // Schedule the download in background
        try {
            logger.d("Submitting remote config download task")
            requestRemoteConfig(delayMs = fetchDelay())
        } catch (ex: Exception) {
            logger.w("Failed to schedule remote config download", ex)
            clearInFlightRequest()
        }
    }

    private fun fetchDelay(): Long =
        (fetchDelayOverrideMs ?: runCatching(fetchDelayMs).getOrDefault(0L)).coerceIn(0L, FETCH_JITTER_MAX_MS)

    /** A config is refreshed only once it has expired; there is no early refresh window. */
    private fun shouldRefresh(remoteConfig: RemoteConfig): Boolean = isExpired(remoteConfig)

    fun getRemoteConfig(timeout: Long, timeUnit: TimeUnit): RemoteConfig? {
        if (!enabled) {
            logger.d("Returning null remote config because the configuration endpoint is disabled")
            return null
        }

        val memoryConfig = store.current()
        if (memoryConfig != null) {
            if (shouldRefresh(memoryConfig)) {
                logger.d("In-memory remote config has expired; scheduling background refresh")
                scheduleDownloadIfRequired()
            }
            logger.d(
                "Returning remote config from in-memory cache " +
                    "tag=${memoryConfig.configurationTag ?: "<null>"} expiry=${memoryConfig.configurationExpiry.time}"
            )
            return memoryConfig
        }

        logState("getRemoteConfig cache miss")
        logger.d("No valid in-memory remote config was available; requesting with timeout=$timeout $timeUnit")

        return try {
            val remoteConfig = requestRemoteConfig().get(timeout, timeUnit)
            if (remoteConfig != null && !isExpired(remoteConfig)) {
                logger.i(
                    "Remote config request completed successfully " +
                        "tag=${remoteConfig.configurationTag ?: "<null>"} " +
                        "expiry=${remoteConfig.configurationExpiry.time}"
                )
                remoteConfig
            } else {
                logger.w(
                    "Remote config request completed without returning a valid config"
                )
                store.current()
            }
        } catch (ex: Exception) {
            logger.w("Failed to load remote config within the requested timeout", ex)
            store.current()
        }
    }

    fun getRemoteConfig(): Future<RemoteConfig?> {
        if (!enabled) {
            logger.d("Returning null future because remote config is disabled")
            return nullFuture
        }

        try {
            return requestRemoteConfig()
        } catch (ex: Exception) {
            logger.w("Failed to create remote config request future", ex)
            return nullFuture
        }
    }

    fun peekRemoteConfig(): RemoteConfig? {
        if (!enabled) {
            return null
        }

        return store.current()
    }

    private fun isExpired(remoteConfig: RemoteConfig): Boolean =
        isRemoteConfigExpired(remoteConfig, clock)

    /** @param delayMs how long the background task waits before fetching. */
    private fun requestRemoteConfig(delayMs: Long = 0L): Future<RemoteConfig?> {
        currentInFlightRequest()?.let {
            logger.d("Reusing in-flight remote config request")
            return it
        }

        return synchronized(requestLock) {
            currentInFlightRequest()?.also {
                logger.d("Reusing in-flight remote config request after acquiring the lock")
                return@synchronized it
            }

            val currentConfig = store.current()
            if (currentConfig != null && !shouldRefresh(currentConfig)) {
                logger.d("Returning fresh in-memory remote config without scheduling a request")
                return@synchronized immediateFuture(currentConfig)
            }
            logger.d("Submitting remote config request task to the background executor")
            submitRemoteConfigRequest(delayMs).also {
                inFlightRequest = it
            }
        }
    }

    private fun submitRemoteConfigRequest(delayMs: Long): Future<RemoteConfig?> {
        return backgroundTaskService.submitTask(
            TaskType.REMOTE_CONFIG,
            Callable<RemoteConfig?> {
                try {
                    // while waiting the request stays in flight, so other errors do not queue more
                    if (waitBeforeFetch(delayMs)) loadOrRequestRemoteConfig() else store.currentOrExpired()
                } finally {
                    clearInFlightRequest()
                }
            }
        )
    }

    /** Returns false if the wait was interrupted (the SDK is shutting down), so no fetch is sent. */
    private fun waitBeforeFetch(delayMs: Long): Boolean {
        if (delayMs <= 0L) {
            return true
        }
        logger.i("Delaying remote config fetch by ${delayMs}ms")
        return try {
            Thread.sleep(delayMs)
            true
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.d("Remote config fetch delay was interrupted; skipping the fetch")
            false
        }
    }

    private fun loadOrRequestRemoteConfig(): RemoteConfig? {
        val cachedConfig = store.currentOrExpired()
        logState("requestRemoteConfig", cachedConfig)
        if (isCooldownActive()) {
            logger.i("Skipping remote config request because cooldown is active ${cooldownDescription()}")
            return cachedConfig
        }

        return store.withCrossProcessLock {
            requestRemoteConfigWithLock()
        } ?: cachedConfig
    }

    private fun requestRemoteConfigWithLock(): RemoteConfig? {
        val lockedConfig = store.reloadCurrentOrExpired()
        if (isCooldownActiveUnderLock() || countUnfinishedRequest()) {
            return lockedConfig
        }

        if (lockedConfig != null && !shouldRefresh(lockedConfig)) {
            logger.d(
                "Reloaded remote config from storage after acquiring cross-process lock and it does not " +
                    "need refresh; skipping network request ${describeRemoteConfig(lockedConfig)}"
            )
            return lockedConfig
        }

        // the connection may have dropped since the download was scheduled
        if (!isNetworkAvailable()) {
            logger.i("Skipping remote config request because there is no network connection")
            return lockedConfig
        }

        logger.d("Config needs refresh or is not present; requesting remote config from the endpoint")
        return requestAndStoreRemoteConfig(lockedConfig)
    }

    private fun isCooldownActiveUnderLock(): Boolean {
        val active = store.reloadCooldownUntil() > clock.currentTimeMillis()
        if (active) {
            logger.i(
                "Skipping remote config request after acquiring cross-process lock because " +
                    "cooldown is active ${cooldownDescription()}"
            )
        }
        return active
    }

    /**
     * When the app was closed or crashed while the last fetch was waiting for its response, counts
     * it now as one failure and returns true (no fetch now), so a fetch that never completes still
     * backs off. Called under the cross-process lock, so no other process is fetching.
     */
    private fun countUnfinishedRequest(): Boolean {
        if (!store.takeUnfinishedRequest()) {
            return false
        }
        startBackoff(retryAfterMs = null, reason = "The last remote config request never finished")
        return true
    }

    private fun requestAndStoreRemoteConfig(lockedConfig: RemoteConfig?): RemoteConfig? {
        val deviceId = try {
            deviceIdProvider()
        } catch (ex: Exception) {
            logger.w("Failed to load device ID for remote config request", ex)
            null
        }
        val request = RemoteConfigRequest(config, notifier, lockedConfig, clock, deviceId)
        store.markRequestSent()
        try {
            return handleResponse(request, request.requestConfig(), lockedConfig)
        } finally {
            store.clearRequestSent()
        }
    }

    private fun handleResponse(
        request: RemoteConfigRequest,
        refreshedConfig: RemoteConfig?,
        lockedConfig: RemoteConfig?
    ): RemoteConfig? {
        if (refreshedConfig != null) {
            logger.i(
                "Received remote config from the endpoint; persisting response " +
                    describeRemoteConfig(refreshedConfig)
            )
            store.store(refreshedConfig)
            store.clearCooldown()
            logState("remote config stored", refreshedConfig)
            return refreshedConfig
        }

        if (request.notSent) {
            // nothing reached the network: only a request that was actually sent can fail
            logState("remote config request not sent", lockedConfig)
            return lockedConfig
        }

        val (failedCooldownUntil, anchor) = startBackoff(
            request.retryAfterMs,
            reason = "Remote config request did not return a config"
        )
        val unchangedConfig = request.notModifiedConfig
        if (unchangedConfig != null) {
            return keepRulesUntilBackoffEnds(unchangedConfig, failedCooldownUntil, anchor)
        }
        logState("remote config request failed", lockedConfig)
        return lockedConfig
    }

    /**
     * Counts one failed fetch: starts the jittered backoff for the current failure count and
     * increments it. Returns when the backoff ends and its anchor, so rules kept through it (a
     * failed 304) end at the same moment.
     */
    private fun startBackoff(retryAfterMs: Long?, reason: String): Pair<Long, TimeAnchor> {
        // failureCount was reloaded from disk by reloadCooldownUntil() under the cross-process lock
        val failureIndex = store.failureCount()
        val anchor = TimeAnchor.now(clock)
        val cooldown = computeCooldown(failureIndex, nowMs = anchor.wallMs, retryAfterMs = retryAfterMs)
        val cooldownUntil = cooldown.cooldownUntilMs
        store.setCooldownUntil(cooldownUntil, failureIndex + 1, anchor)
        logger.w(
            "$reason; starting backoff " +
                "k=$failureIndex ceilingMs=${cooldown.ceilingMs} " +
                "retryAfterMs=${retryAfterMs ?: "<none>"} " +
                "durationMs=${cooldown.durationMs} until=$cooldownUntil"
        )
        return cooldownUntil to anchor
    }

    /**
     * A 304 confirmed the cached rules are still current, but its max-age was unusable. The rules
     * keep applying until the backoff ends (the next fetch is not allowed before then anyway); the
     * tag and lifetime are kept, so the next fetch sends the same ETag.
     */
    private fun keepRulesUntilBackoffEnds(
        unchangedConfig: RemoteConfig,
        cooldownUntil: Long,
        cooldownAnchor: TimeAnchor
    ): RemoteConfig {
        val keptConfig = RemoteConfig(
            unchangedConfig.configurationTag,
            Date(cooldownUntil),
            unchangedConfig.discardRules,
            unchangedConfig.configurationLifetimeMs,
            expiryAnchor = cooldownAnchor
        )
        logger.i(
            "Remote config HTTP 304 confirmed the cached rules; keeping them until the backoff ends " +
                describeRemoteConfig(keptConfig)
        )
        store.store(keptConfig)
        logState("remote config kept after failed 304", keptConfig)
        return keptConfig
    }

    private fun currentInFlightRequest(): Future<RemoteConfig?>? = synchronized(requestLock) {
        val request = inFlightRequest
        if (request?.isDone == true) {
            logger.d("Clearing completed in-flight remote config request")
            inFlightRequest = null
            return null
        }

        request
    }

    private fun clearInFlightRequest() = synchronized(requestLock) {
        inFlightRequest = null
    }

    private fun isCooldownActive(): Boolean = store.cooldownUntil() > clock.currentTimeMillis()

    private fun isCachedCooldownActive(): Boolean {
        return store.cachedCooldownUntil() > clock.currentTimeMillis()
    }

    private fun cooldownDescription(until: Long = store.cachedCooldownUntil()): String {
        return "cooldownUntil=$until remainingMs=${(until - clock.currentTimeMillis()).coerceAtLeast(0)}"
    }

    private fun logState(marker: String, remoteConfig: RemoteConfig? = null) {
        logger.d(
            "Remote config state marker=$marker inFlight=${currentInFlightRequest() != null} " +
                "config=${remoteConfig?.let(::describeRemoteConfig) ?: "<none>"} " +
                cooldownDescription()
        )
    }

    private fun describeRemoteConfig(remoteConfig: RemoteConfig): String {
        return "tag=${remoteConfig.configurationTag ?: "<null>"}, " +
            "expiry=${remoteConfig.configurationExpiry.time}, " +
            "discardRules=${remoteConfig.discardRules.size}"
    }

    private fun immediateFuture(remoteConfig: RemoteConfig?) = object : Future<RemoteConfig?> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun get(): RemoteConfig? = remoteConfig
        override fun get(timeout: Long, unit: TimeUnit?): RemoteConfig? = remoteConfig
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
    }

    internal companion object {
        /** Upper bound of the random delay before each fetch. */
        val FETCH_JITTER_MAX_MS = TimeUnit.SECONDS.toMillis(60)

        /**
         * Test harness hook, used only by the end-to-end (Mazerunner) scenarios: when set, every
         * fetch waits exactly this long instead of a random 0..[FETCH_JITTER_MAX_MS], so a
         * scenario does not wait up to a minute for the config. Never set by the SDK itself.
         */
        @JvmStatic
        @Volatile
        var fetchDelayOverrideMs: Long? = null

        /** Retry delay ceiling after the first failed fetch (k = 0). */
        val BACKOFF_BASE_MS = TimeUnit.MINUTES.toMillis(15)

        /** Maximum retry delay ceiling. */
        val BACKOFF_CAP_MS = TimeUnit.HOURS.toMillis(24)

        const val BACKOFF_MULTIPLIER = 4.0

        /**
         * Computes the next allowed fetch time using exponential backoff with Equal Jitter:
         *
         * ```
         * ceiling = min(CAP, BASE * MULTIPLIER^k)
         * wait    = ceiling / 2 + random(0, ceiling / 2)
         * wait    = min(CAP, max(wait, Retry-After))   when the server sent Retry-After
         * ```
         *
         * Retry-After can only lengthen the wait, never shorten it below the backoff.
         *
         * @param failureIndex `k`, the number of consecutive failures before this one
         * @param jitterMs fixed jitter for tests, clamped to `[0, ceiling / 2]`
         * @param retryAfterMs the server's `Retry-After`, if it sent one
         */
        internal fun computeCooldown(
            failureIndex: Int,
            jitterMs: Long? = null,
            nowMs: Long = System.currentTimeMillis(),
            retryAfterMs: Long? = null
        ): CooldownComputation {
            val ceilingMs = backoffCeiling(failureIndex)
            val halfMs = ceilingMs / 2
            val jitter = (jitterMs ?: Random.Default.nextLong(0L, halfMs + 1)).coerceIn(0L, halfMs)
            val backoffMs = halfMs + jitter
            val durationMs = maxOf(backoffMs, retryAfterMs ?: 0L).coerceAtMost(BACKOFF_CAP_MS)
            return CooldownComputation(
                ceilingMs = ceilingMs,
                durationMs = durationMs,
                cooldownUntilMs = nowMs + durationMs
            )
        }

        internal fun backoffCeiling(failureIndex: Int): Long {
            val k = failureIndex.coerceAtLeast(0)
            // pow() saturates to Infinity for large k, which min() then clamps to the cap
            val ceiling = BACKOFF_BASE_MS * Math.pow(BACKOFF_MULTIPLIER, k.toDouble())
            return minOf(BACKOFF_CAP_MS.toDouble(), ceiling).toLong()
        }

        internal data class CooldownComputation(
            val ceilingMs: Long,
            val durationMs: Long,
            val cooldownUntilMs: Long
        )

        val nullFuture = object : Future<RemoteConfig?> {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
            override fun get(): RemoteConfig? = null
            override fun get(timeout: Long, unit: TimeUnit?): RemoteConfig? = get()
            override fun isCancelled(): Boolean = false
            override fun isDone(): Boolean = true
        }
    }
}
