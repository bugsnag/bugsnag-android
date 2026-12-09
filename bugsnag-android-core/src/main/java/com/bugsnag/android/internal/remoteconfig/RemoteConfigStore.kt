package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.Logger
import com.bugsnag.android.NoopLogger
import com.bugsnag.android.RemoteConfig
import com.bugsnag.android.internal.JsonHelper
import com.bugsnag.android.internal.toHexString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Suppress("TooManyFunctions")
internal class RemoteConfigStore(
    val configDir: File,
    val appVersionCode: Int,
    private val logger: Logger = NoopLogger,
    private val clock: RemoteConfigClock = RemoteConfigClock.SYSTEM,
    /**
     * Where the cooldown marker lives. It is kept out of the cache directory by default because
     * Android may clear the cache under storage pressure, which would reset the backoff; the
     * config itself can always be fetched again, but the backoff protects the config service.
     */
    val cooldownDir: File = configDir,
    /**
     * Which API key, release stage and config endpoint this store is for ([remoteConfigScope]).
     * The config file and the cooldown marker are stamped with it, and a file stamped with a
     * different scope is deleted when loaded, so changing any of them starts with a fresh config
     * and backoff. Files written without a scope (older SDKs) are accepted. `null` disables this.
     */
    private val scope: String? = null,
) {

    private val lock = ReentrantLock()

    @Volatile
    private var current: RemoteConfig? = null

    @Volatile
    private var cachedCooldownUntil: Long = 0L

    @Volatile
    private var cachedFailureCount: Int = 0

    /** When [cachedCooldownUntil] was set; in the same boot the cooldown is timed by the uptime clock. */
    @Volatile
    private var cachedCooldownAnchor: TimeAnchor? = null

    init {
        currentOrExpired()
        // loads the marker into the cache (the saved time and its anchor, not the translated time)
        cooldownUntil()
    }

    /**
     * Deletes the cached config, cooldown and lock files left behind by other app versions, so
     * stale discard rules and backoff state are never carried across an upgrade.
     */
    fun sweep() {
        lock.withLock {
            val keep = setOf(
                configFileName(),
                "${configFileName()}.new",
                cooldownFile().name,
                cooldownTempFile().name,
                requestMarkerFile().name,
                lockFile().name
            )
            listOf(configDir, cooldownDir).distinct().forEach { dir ->
                val stale = dir.listFiles()?.filter { it.name !in keep }.orEmpty()
                if (stale.isNotEmpty()) {
                    val deleted = stale.count { it.delete() }
                    logger.i(
                        "Swept $deleted of ${stale.size} stale remote config file(s) from ${dir.absolutePath}: " +
                            stale.joinToString { it.name }
                    )
                }
            }
        }
    }

    /**
     * Returns the current in-memory config if it is still valid (or `null` if it has expired).
     */
    fun current(): RemoteConfig? {
        val memoryConfig = current
        if (memoryConfig != null && !isExpired(memoryConfig)) {
            return memoryConfig
        }

        return null
    }

    /** Returns the in-memory config, including an expired value, without reading from disk. */
    fun cachedCurrentOrExpired(): RemoteConfig? = current

    /**
     * Returns the current RemoteConfig if is has been loaded, but return the last known "good"
     * config if there isn't a valid "current".
     */
    fun currentOrExpired(): RemoteConfig? {
        val memoryConfig = current
        if (memoryConfig != null) {
            logger.d(
                "Remote config already loaded in memory; returning cached config " +
                    describeRemoteConfig(memoryConfig)
            )
            return memoryConfig
        }

        // Load from disk if in-memory config is null
        lock.withLock {
            // Double-check after acquiring lock
            val recheck = current
            if (recheck != null) {
                logger.d(
                    "Remote config became available in memory while waiting for the lock; " +
                        "returning ${describeRemoteConfig(recheck)}"
                )
                return recheck
            }

            val diskConfig = loadFromDisk()
            if (diskConfig != null) {
                current = diskConfig
                logger.d("Loaded remote config from disk for currentOrExpired() ${describeRemoteConfig(diskConfig)}")
                return diskConfig
            }

            logger.d("No remote config available in memory or on disk for currentOrExpired()")
        }

        return null
    }

    /**
     * Reloads the disk cache even when this process has an in-memory value. This is used after
     * acquiring the cross-process request lock, when another process may have refreshed it.
     */
    fun reloadCurrentOrExpired(): RemoteConfig? = lock.withLock {
        val diskConfig = loadFromDisk()
        if (diskConfig != null) {
            current = diskConfig
            logger.d("Reloaded remote config from disk after cross-process lock ${describeRemoteConfig(diskConfig)}")
            diskConfig
        } else {
            current
        }
    }

    /**
     * Loads the RemoteConfig, favouring the in-memory version over loading from disk.
     * Always validates the expiry time before returning.
     */
    fun load(): RemoteConfig? {
        val memoryConfig = current()
        if (memoryConfig != null) {
            logger.d("Loaded remote config from memory ${describeRemoteConfig(memoryConfig)}")
            return memoryConfig
        }

        // Load from disk if in-memory config is null or expired
        lock.withLock {
            // Double-check after acquiring lock
            val recheck = current()
            if (recheck != null) {
                logger.d("Loaded remote config from memory after lock recheck ${describeRemoteConfig(recheck)}")
                return recheck
            }

            val diskConfig = loadFromDisk()
            if (diskConfig != null) {
                current = diskConfig
                if (!isExpired(diskConfig)) {
                    logger.d("Loaded remote config from disk into memory ${describeRemoteConfig(diskConfig)}")
                    return diskConfig
                } else {
                    logger.d("Loaded expired remote config from disk into memory ${describeRemoteConfig(diskConfig)}")
                }
            } else {
                logger.d("No remote config file was available to load from disk")
            }
        }

        return null
    }

    /**
     * Atomically stores the RemoteConfig both in memory and to disk.
     */
    fun store(remoteConfig: RemoteConfig) {
        lock.withLock {
            // Update in-memory first
            current = remoteConfig

            // Then persist to disk atomically
            val configFile = File(configDir, configFileName())
            val tempFile = File(configDir, "${configFileName()}.new")
            try {

                // Ensure config directory exists
                if (!configDir.exists() && !configDir.mkdirs() && !configDir.exists()) {
                    logger.w("Failed to create remote config directory at ${configDir.absolutePath}")
                }

                // Write to a temporary file first, synced to storage so the rename below can
                // never put an empty or partly written file in place after a power loss
                writeSynced(tempFile, JsonHelper.serialize(remoteConfig.withScope(scope)))

                // Atomically move temp file to final location
                var stored = tempFile.renameTo(configFile)
                if (!stored) {
                    // If rename fails, try to delete the old file and rename again
                    configFile.delete()
                    stored = tempFile.renameTo(configFile)
                }

                if (stored) {
                    logger.i(
                        "Stored remote config on disk at ${configFile.absolutePath} " +
                            "${describeRemoteConfig(remoteConfig)} fileExists=${configFile.exists()}"
                    )
                } else {
                    logger.w(
                        "Failed to move remote config into place at ${configFile.absolutePath} " +
                            "tempExists=${tempFile.exists()}"
                    )
                    tempFile.delete()
                }
            } catch (ex: IOException) {
                // If disk write fails (e.g. the disk is full), keep the in-memory version; the
                // previous file is untouched, and the partly written temp file is removed
                tempFile.delete()
                logger.w("Failed to persist remote config to disk at ${configDir.absolutePath}/${configFileName()}", ex)
            }
        }
    }

    /**
     * When the cooldown ends, as a time on the current wall clock. A cooldown set in this boot is
     * timed by the uptime clock, so changing the device date neither shortens nor extends it.
     */
    fun cooldownUntil(): Long = lock.withLock {
        val cached = cachedCooldownUntil()
        if (cached > clock.currentTimeMillis()) {
            return@withLock cached
        }

        readCooldownUntil()
    }

    /** Returns the in-memory cooldown end (see [cooldownUntil]) without reading from disk. */
    fun cachedCooldownUntil(): Long = effectiveUntil(cachedCooldownUntil, cachedCooldownAnchor)

    /** Reloads the marker from disk after acquiring the cross-process request lock. */
    fun reloadCooldownUntil(): Long = lock.withLock {
        cachedCooldownUntil = 0L
        cachedFailureCount = 0
        cachedCooldownAnchor = null
        readCooldownUntil()
    }

    private fun effectiveUntil(untilMs: Long, anchor: TimeAnchor?): Long =
        if (untilMs <= 0L || anchor == null) untilMs else anchor.effectiveUntil(untilMs, clock)

    /**
     * Returns the number of consecutive failed fetches recorded by the last cooldown marker. This
     * survives the cooldown expiring and is only reset by [clearCooldown] (a successful fetch).
     * Callers that coordinate across processes should call [reloadCooldownUntil] first.
     */
    fun failureCount(): Int = cachedFailureCount

    /**
     * Runs [block] while holding the per-version lock shared by all app processes. The lock wait
     * is bounded so an abandoned or slow peer cannot block event delivery indefinitely.
     */
    @Suppress("NestedBlockDepth", "ReturnCount")
    fun <T> withCrossProcessLock(block: () -> T): T? {
        try {
            if (!configDir.exists() && !configDir.mkdirs() && !configDir.exists()) {
                logger.w("Failed to create remote config directory at ${configDir.absolutePath} for cross-process lock")
                return null
            }

            RandomAccessFile(lockFile(), "rw").channel.use { channel ->
                val deadline = System.currentTimeMillis() + CROSS_PROCESS_LOCK_WAIT_MS
                var fileLock = tryAcquireLock(channel)
                while (fileLock == null && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(CROSS_PROCESS_LOCK_RETRY_MS)
                    } catch (ex: InterruptedException) {
                        Thread.currentThread().interrupt()
                        logger.w("Interrupted while waiting for remote config cross-process lock", ex)
                        return null
                    }
                    fileLock = tryAcquireLock(channel)
                }

                if (fileLock == null) {
                    logger.w("Timed out waiting for remote config cross-process lock")
                    return null
                }

                try {
                    logger.d("Acquired remote config cross-process lock")
                    return block()
                } finally {
                    fileLock.release()
                    logger.d("Released remote config cross-process lock")
                }
            }
        } catch (ex: IOException) {
            logger.w("Failed to acquire remote config cross-process lock", ex)
            return null
        }
    }

    private fun readCooldownUntil(): Long {
        migrateLegacyCooldown()
        val cooldownFile = cooldownFile()
        return try {
            if (!cooldownFile.exists()) {
                return 0L
            }

            val lines = cooldownFile.readText().trim().lines()
            val savedUntil = lines.firstOrNull()?.trim()?.toLongOrNull()
            val anchor = readMarkerAnchor(lines)
            val until = savedUntil?.let { effectiveUntil(it, anchor) }
            // markers written before backoff was introduced only hold the timestamp, and imply
            // that at least one fetch has already failed
            val failureCount = lines.getOrNull(1)?.trim()?.toIntOrNull()?.coerceAtLeast(0)
                ?: LEGACY_MARKER_FAILURE_COUNT
            val unusable = handleUnusableCooldown(lines, savedUntil, anchor, until, failureCount)
            if (unusable != null) {
                return unusable
            }

            savedUntil?.let {
                cachedCooldownUntil = it
                cachedCooldownAnchor = anchor
                cachedFailureCount = failureCount
                logger.d(
                    "Loaded remote config cooldown marker until=$until failureCount=$cachedFailureCount " +
                        "file=${cooldownFile.absolutePath}"
                )
                until
            } ?: run {
                logger.w("Invalid remote config cooldown marker at ${cooldownFile.absolutePath}; deleting it")
                cooldownFile.delete()
                0L
            }
        } catch (ex: IOException) {
            cachedCooldownUntil = 0L
            cachedCooldownAnchor = null
            logger.w("Failed to read remote config cooldown marker at ${cooldownFile.absolutePath}", ex)
            0L
        } catch (ex: SecurityException) {
            cachedCooldownUntil = 0L
            cachedCooldownAnchor = null
            logger.w("Cannot access remote config cooldown marker at ${cooldownFile.absolutePath}", ex)
            0L
        }
    }

    /**
     * Records the backoff in memory and on disk. The marker is written to a temp file and renamed
     * into place, so a crash or a full disk mid-write leaves the previous marker intact instead of
     * an empty or truncated one (which would silently reset the backoff).
     */
    fun setCooldownUntil(
        timestamp: Long,
        failureCount: Int = cachedFailureCount,
        anchor: TimeAnchor = TimeAnchor.now(clock)
    ) = lock.withLock {
        cachedCooldownUntil = timestamp
        cachedFailureCount = failureCount
        cachedCooldownAnchor = anchor
        val cooldownFile = cooldownFile()
        val tempFile = cooldownTempFile()
        try {
            if (!cooldownDir.exists() && !cooldownDir.mkdirs() && !cooldownDir.exists()) {
                logger.w("Failed to create remote config directory at ${cooldownDir.absolutePath} for cooldown marker")
                return@withLock
            }
            // until, failure count, scope (may be empty), then the anchor (wall time, uptime, boot
            // count); older SDKs read only the lines they know
            val marker = listOf(
                timestamp.toString(),
                failureCount.toString(),
                scope.orEmpty(),
                anchor.wallMs.toString(),
                anchor.elapsedMs?.toString().orEmpty(),
                anchor.bootCount?.toString().orEmpty()
            ).joinToString("\n")
            writeSynced(tempFile, marker.toByteArray(Charsets.UTF_8))
            var stored = tempFile.renameTo(cooldownFile)
            if (!stored) {
                cooldownFile.delete()
                stored = tempFile.renameTo(cooldownFile)
            }
            if (stored) {
                logger.i(
                    "Stored remote config cooldown marker until=$timestamp failureCount=$failureCount " +
                        "file=${cooldownFile.absolutePath}"
                )
            } else {
                tempFile.delete()
                logger.w("Failed to move remote config cooldown marker into place at ${cooldownFile.absolutePath}")
            }
        } catch (ex: IOException) {
            tempFile.delete()
            logger.w("Failed to persist remote config cooldown marker", ex)
        }
    }

    /**
     * Records that a fetch has been sent. Deleted by [clearRequestSent] once its outcome is saved,
     * so a marker found later means the app was closed or crashed before the response arrived:
     * see [takeUnfinishedRequest]. Called under the cross-process lock.
     */
    fun markRequestSent() = lock.withLock {
        val marker = requestMarkerFile()
        try {
            if (!cooldownDir.exists() && !cooldownDir.mkdirs() && !cooldownDir.exists()) {
                logger.w("Failed to create ${cooldownDir.absolutePath} for the remote config request marker")
                return@withLock
            }
            // the scope only: a marker left by another API key, release stage or endpoint is ignored
            writeSynced(marker, scope.orEmpty().toByteArray(Charsets.UTF_8))
        } catch (ex: IOException) {
            logger.w("Failed to write remote config request marker ${marker.absolutePath}", ex)
        }
    }

    /** The outcome of the fetch marked by [markRequestSent] has been recorded. */
    fun clearRequestSent() = lock.withLock {
        requestMarkerFile().delete()
    }

    /**
     * True when a fetch was sent (in this or an earlier launch) and its outcome was never
     * recorded, because the app was closed or crashed first. The marker is deleted, so the fetch
     * is only counted once. Called under the cross-process lock, so no other process is fetching.
     */
    fun takeUnfinishedRequest(): Boolean = lock.withLock {
        val marker = requestMarkerFile()
        if (!marker.exists()) {
            return@withLock false
        }
        val markerScope = try {
            marker.readText().trim()
        } catch (ex: IOException) {
            logger.w("Failed to read remote config request marker ${marker.absolutePath}", ex)
            null
        }
        marker.delete()
        !isOtherScope(markerScope)
    }

    fun clearCooldown() = lock.withLock {
        cachedCooldownUntil = 0L
        cachedFailureCount = 0
        cachedCooldownAnchor = null
        listOf(cooldownFile(), legacyCooldownFile()).distinct().filter { it.exists() }.forEach { file ->
            file.delete()
            logger.d("Cleared remote config cooldown marker file=${file.absolutePath}")
        }
    }

    fun diagnostics(): String = lock.withLock {
        val configFile = File(configDir, configFileName())
        "memory=${current?.let(::describeRemoteConfig) ?: "<none>"}, " +
            "diskExists=${configFile.exists()}, diskReadable=${configFile.canRead()}, " +
            "cachedCooldownUntil=$cachedCooldownUntil, failureCount=$cachedFailureCount"
    }

    fun clear() {
        lock.withLock {
            logger.d("Clearing remote config from memory and disk")
            current = null
            deleteConfigFiles()
            clearCooldown()
            requestMarkerFile().delete()
        }
    }

    private fun loadFromDisk(): RemoteConfig? {
        val configFile = File(configDir, configFileName())
        if (!configFile.exists()) {
            logger.d("Remote config file does not exist on disk at ${configFile.absolutePath}")
            return null
        }

        if (!configFile.canRead()) {
            logger.w("Remote config file exists but is not readable at ${configFile.absolutePath}")
            return null
        }

        return try {
            configFile.inputStream().use { inputStream ->
                val map = JsonHelper.deserialize(inputStream)
                val parsed = RemoteConfig.fromJsonMap(map)
                val remoteConfig = parsed?.takeUnless { isOtherScope(it.configurationScope) }
                if (parsed != null && remoteConfig == null) {
                    logger.i(
                        "Remote config at ${configFile.absolutePath} was fetched for another API key, " +
                            "release stage or config endpoint; deleting it"
                    )
                    configFile.delete()
                } else if (remoteConfig != null) {
                    logger.d(
                        "Parsed remote config from disk at ${configFile.absolutePath} " +
                            describeRemoteConfig(remoteConfig)
                    )
                } else {
                    logger.w("Remote config file at ${configFile.absolutePath} did not contain a valid config")
                }
                remoteConfig
            }
        } catch (ex: Exception) {
            // If parsing fails, delete the corrupted file
            logger.w("Failed to parse remote config file at ${configFile.absolutePath}; deleting corrupted file", ex)
            configFile.delete()
            null
        }
    }

    private fun isExpired(remoteConfig: RemoteConfig): Boolean =
        isRemoteConfigExpired(remoteConfig, clock)

    private fun deleteConfigFiles() {
        val configFile = File(configDir, configFileName())
        val tempFile = File(configDir, "${configFileName()}.new")
        configFile.delete()
        tempFile.delete()
        logger.d(
            "Deleted remote config files configExists=${configFile.exists()} tempExists=${tempFile.exists()}"
        )
    }

    /**
     * Writes [bytes] to [file] and waits until they are on storage (`fsync`) before returning, so
     * a temp file is complete before it is renamed into place. Runs on the remote config background
     * thread only, never on the main thread. A failed sync throws (SyncFailedException is an
     * IOException), and the caller then leaves the previous file untouched.
     */
    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    /** True when [storedScope] was written for a different scope than this store's. */
    private fun isOtherScope(storedScope: String?): Boolean =
        scope != null && !storedScope.isNullOrEmpty() && storedScope != scope

    private fun cooldownFile(): File = File(cooldownDir, "${configFileName()}.cooldown")

    private fun cooldownTempFile(): File = File(cooldownDir, "${configFileName()}.cooldown.new")

    private fun requestMarkerFile(): File = File(cooldownDir, "${configFileName()}.request")

    /** Where markers were written before [cooldownDir] existed (next to the config). */
    private fun legacyCooldownFile(): File = File(configDir, "${configFileName()}.cooldown")

    /**
     * Moves a marker written by an older SDK into [cooldownDir], so an active backoff survives
     * the upgrade. Kept best-effort: if the move fails the legacy marker is simply ignored.
     */
    /**
     * When the marker cannot be used as it is, deals with it and returns the cooldown end to use;
     * `null` when it is fine.
     */
    private fun handleUnusableCooldown(
        lines: List<String>,
        savedUntil: Long?,
        anchor: TimeAnchor?,
        until: Long?,
        failureCount: Int
    ): Long? {
        val maxUntil = clock.currentTimeMillis() + MAX_COOLDOWN_MS
        return when {
            // a marker for another API key, release stage or endpoint is not this backoff
            isOtherScope(lines.getOrNull(2)?.trim()) ->
                discardCooldown("it belongs to another API key, release stage or config endpoint")
            savedUntil != null && anchor?.isClockSetBackSince(clock) == true ->
                endCooldownAfterClockSetBack(anchor, failureCount)
            // No cooldown we write is beyond the cap, so such a marker is corrupt or the device
            // clock moved backwards: honouring it could suppress remote config indefinitely.
            until != null && until > maxUntil ->
                discardCooldown("until=$until is beyond the maximum until=$maxUntil")
            else -> null
        }
    }

    /** Deletes the cooldown marker and resets the failure count; returns the cooldown end (none). */
    private fun discardCooldown(reason: String): Long {
        val cooldownFile = cooldownFile()
        logger.w("Remote config cooldown marker is not usable because $reason; deleting ${cooldownFile.absolutePath}")
        cooldownFile.delete()
        cachedCooldownUntil = 0L
        cachedFailureCount = 0
        cachedCooldownAnchor = null
        return 0L
    }

    /**
     * The device clock was set back since the cooldown was saved (after a reboot, or without an
     * uptime clock), so its end time cannot be trusted: the cooldown ends now, as an expiry saved
     * in the future does (the same check). The failure count is kept, so if the service is still
     * failing the next fetch moves on to the next backoff step.
     */
    private fun endCooldownAfterClockSetBack(anchor: TimeAnchor, failureCount: Int): Long {
        val now = TimeAnchor.now(clock)
        logger.w(
            "Remote config cooldown was saved at ${anchor.wallMs}, after the current time ${now.wallMs}: " +
                "the device clock was set back; ending the cooldown, failureCount=$failureCount kept"
        )
        setCooldownUntil(now.wallMs, failureCount, now)
        return now.wallMs
    }

    /** The anchor saved on lines 4-6 of a cooldown marker; `null` for markers written before them. */
    private fun readMarkerAnchor(lines: List<String>): TimeAnchor? =
        lines.getOrNull(MARKER_LINE_ANCHOR_WALL)?.trim()?.toLongOrNull()?.let { wallMs ->
            TimeAnchor(
                wallMs,
                lines.getOrNull(MARKER_LINE_ANCHOR_UPTIME)?.trim()?.toLongOrNull(),
                lines.getOrNull(MARKER_LINE_ANCHOR_BOOT_COUNT)?.trim()?.toIntOrNull()
            )
        }

    private fun migrateLegacyCooldown() {
        val legacy = legacyCooldownFile()
        val target = cooldownFile()
        if (legacy == target || !legacy.exists()) {
            return
        }
        try {
            if (!target.exists()) {
                cooldownDir.mkdirs()
                if (!legacy.renameTo(target)) {
                    target.writeText(legacy.readText())
                }
                logger.i("Moved remote config cooldown marker from ${legacy.absolutePath} to ${target.absolutePath}")
            }
            legacy.delete()
        } catch (ex: IOException) {
            logger.w("Failed to move legacy remote config cooldown marker ${legacy.absolutePath}", ex)
        }
    }

    private fun lockFile(): File = File(configDir, "${configFileName()}.lock")

    private fun tryAcquireLock(channel: java.nio.channels.FileChannel) = try {
        channel.tryLock()
    } catch (_: OverlappingFileLockException) {
        null
    }

    private fun configFileName(): String = "core-$appVersionCode.json"

    private fun describeRemoteConfig(remoteConfig: RemoteConfig): String {
        return "tag=${remoteConfig.configurationTag ?: "<null>"}, " +
            "expiry=${remoteConfig.configurationExpiry.time}, " +
            "discardRules=${remoteConfig.discardRules.size}"
    }

    private companion object {
        const val CROSS_PROCESS_LOCK_WAIT_MS = 5_000L
        const val CROSS_PROCESS_LOCK_RETRY_MS = 50L
        const val LEGACY_MARKER_FAILURE_COUNT = 1
        const val MARKER_LINE_ANCHOR_WALL = 3
        const val MARKER_LINE_ANCHOR_UPTIME = 4
        const val MARKER_LINE_ANCHOR_BOOT_COUNT = 5

        /**
         * Upper bound on a loaded cooldown marker: the jittered backoff never waits longer than its
         * cap, so anything further ahead is corrupt (or the clock moved back) and is deleted.
         */
        val MAX_COOLDOWN_MS = RemoteConfigState.BACKOFF_CAP_MS
    }
}

/**
 * Identifies what a cached config and backoff belong to: the API key, release stage and config
 * endpoint (normalised as requested, so `https://host/` and `https://host/error-config` match).
 * Hashed, so neither file holds the API key itself.
 */
internal fun remoteConfigScope(apiKey: String, releaseStage: String?, configEndpoint: String?): String {
    val endpoint = configEndpoint?.let(RemoteConfigRequest::errorConfigUrl).orEmpty()
    val input = "$apiKey\n${releaseStage.orEmpty()}\n$endpoint"
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.copyOf(SCOPE_BYTES).toHexString()
}

private const val SCOPE_BYTES = 8
