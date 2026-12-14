package com.bugsnag.android.internal.remoteconfig

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.bugsnag.android.RemoteConfig
import java.util.concurrent.TimeUnit

/**
 * Time source for remote config expiry and backoff decisions.
 *
 * [currentTimeMillis] is the device's wall clock, which the user (or the network) can change.
 * [elapsedRealtimeMs] and [bootCount] are optional: when both are available, a duration that
 * started in the current boot is measured with the uptime clock instead, so changing the date has
 * no effect on it. [SYSTEM] has no uptime clock (plain JVM); the SDK uses [AndroidRemoteConfigClock].
 * Tests and the fleet simulator substitute their own clocks.
 */
internal fun interface RemoteConfigClock {
    fun currentTimeMillis(): Long

    /** Time since boot, including deep sleep; never changed by the user. `null` when unknown. */
    fun elapsedRealtimeMs(): Long? = null

    /** Identifies the current boot, as the uptime clock restarts at 0 on each boot. `null` when unknown. */
    fun bootCount(): Int? = null

    companion object {
        @JvmField
        val SYSTEM = RemoteConfigClock { System.currentTimeMillis() }
    }
}

/**
 * The SDK's clock: wall time, [SystemClock.elapsedRealtime] and the boot count
 * (`Settings.Global.BOOT_COUNT`, Android 7.0+). Below Android 7.0 there is no boot count, so every
 * duration falls back to the wall clock.
 */
internal class AndroidRemoteConfigClock(context: Context) : RemoteConfigClock {
    private val appContext = context.applicationContext ?: context

    // the boot count cannot change while this process is alive, so it is read once
    private val currentBootCount: Int? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT)
            }.getOrNull()
        } else {
            null
        }
    }

    override fun currentTimeMillis(): Long = System.currentTimeMillis()

    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

    override fun bootCount(): Int? = currentBootCount
}

/**
 * When a config expiry or a cooldown was set: the wall time, plus the uptime and boot count when
 * known. Saved with it, so the time since then can be measured without trusting the wall clock.
 */
internal data class TimeAnchor(
    val wallMs: Long,
    val elapsedMs: Long? = null,
    val bootCount: Int? = null
) {
    /**
     * Time since this anchor by the uptime clock, or `null` when it cannot be measured that way:
     * no uptime clock, or the device has rebooted since (another boot count).
     */
    fun elapsedSince(clock: RemoteConfigClock): Long? {
        // the uptime clock restarts on each boot, so it only measures time within the anchor's boot
        val anchorElapsed = elapsedMs?.takeIf { bootCount != null && clock.bootCount() == bootCount }
        val elapsedNow = clock.elapsedRealtimeMs()
        return if (anchorElapsed != null && elapsedNow != null && elapsedNow >= anchorElapsed) {
            elapsedNow - anchorElapsed
        } else {
            null
        }
    }

    /**
     * [untilMs] (a wall time set at this anchor) translated to the current wall clock: in the same
     * boot it ends after the same duration by the uptime clock, whatever the date was changed to.
     * After a reboot, or without an uptime clock, [untilMs] is used as it is.
     */
    fun effectiveUntil(untilMs: Long, clock: RemoteConfigClock): Long {
        val elapsed = elapsedSince(clock) ?: return untilMs
        val remainingMs = (untilMs - wallMs) - elapsed
        val now = clock.currentTimeMillis()
        return if (remainingMs > Long.MAX_VALUE - now) Long.MAX_VALUE else now + remainingMs
    }

    /**
     * True when the device clock was set back since this anchor and the uptime clock cannot
     * measure the time since (after a reboot, or without a boot count): the anchor is more than
     * [CLOCK_SET_BACK_TOLERANCE_MS] in the future, so a wall time saved with it cannot be trusted.
     * In the anchor's own boot the uptime clock is used instead, so this is always false there.
     */
    fun isClockSetBackSince(clock: RemoteConfigClock): Boolean =
        elapsedSince(clock) == null && wallMs > clock.currentTimeMillis() + CLOCK_SET_BACK_TOLERANCE_MS

    companion object {
        fun now(clock: RemoteConfigClock): TimeAnchor =
            TimeAnchor(clock.currentTimeMillis(), clock.elapsedRealtimeMs(), clock.bootCount())

        /**
         * How far in the future an anchor may be before the device clock is taken to have been set
         * back since it was saved (matching the iOS SDK). Small differences are normal clock sync.
         */
        val CLOCK_SET_BACK_TOLERANCE_MS = TimeUnit.MINUTES.toMillis(5)
    }
}

/**
 * Whether [remoteConfig] has expired.
 *
 * In the boot its expiry was set in, this is measured with the uptime clock: the config lasts
 * exactly as long as it was given, whatever the date is changed to. Otherwise (after a reboot, or
 * without an uptime clock) the wall clock decides, and the config is also treated as expired when:
 * - its expiry was set more than [TimeAnchor.CLOCK_SET_BACK_TOLERANCE_MS] in the future, which
 *   means the device clock was set back since (as on iOS); or
 * - its expiry is further ahead than any lifetime it could have been given (its own lifetime, or
 *   the backoff cap for rules kept through a failed 304), for configs saved without an anchor.
 */
internal fun isRemoteConfigExpired(remoteConfig: RemoteConfig, clock: RemoteConfigClock): Boolean {
    val expiryMs = remoteConfig.configurationExpiry.time
    val anchor = remoteConfig.expiryAnchor
    val elapsed = anchor?.elapsedSince(clock)
    if (anchor != null && elapsed != null) {
        return elapsed >= expiryMs - anchor.wallMs
    }

    val nowMs = clock.currentTimeMillis()
    val remainingMs = expiryMs - nowMs
    if (remainingMs <= 0L) {
        return true
    }
    if (anchor != null && anchor.isClockSetBackSince(clock)) {
        return true
    }
    val longestMs = maxOf(remoteConfig.configurationLifetimeMs ?: 0L, RemoteConfigState.BACKOFF_CAP_MS)
    return remainingMs > longestMs
}
