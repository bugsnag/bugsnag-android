package com.bugsnag.android.internal.remoteconfig

import com.bugsnag.android.RemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import java.util.concurrent.TimeUnit

class RemoteConfigClockTest {

    /** A device clock: wall time the user can change, uptime and boot count they cannot. */
    private class DeviceClock(
        var wall: Long = START,
        var uptime: Long? = TimeUnit.HOURS.toMillis(5),
        var boot: Int? = 7
    ) : RemoteConfigClock {
        override fun currentTimeMillis() = wall
        override fun elapsedRealtimeMs() = uptime
        override fun bootCount() = boot

        fun advance(ms: Long) {
            wall += ms
            uptime = uptime?.plus(ms)
        }
    }

    private fun configFetchedNow(clock: DeviceClock, lifetimeMs: Long): RemoteConfig {
        val anchor = TimeAnchor.now(clock)
        return RemoteConfig("tag", Date(anchor.wallMs + lifetimeMs), emptyList(), lifetimeMs, expiryAnchor = anchor)
    }

    // ---- same boot: the uptime clock decides -----------------------------------------------------

    @Test
    fun dateSetBackInTheSameBootDoesNotExtendTheConfig() {
        val clock = DeviceClock()
        val config = configFetchedNow(clock, HOUR)

        clock.advance(30 * MINUTE)
        clock.wall -= 2 * DAY
        assertFalse(isRemoteConfigExpired(config, clock))

        clock.advance(30 * MINUTE)
        assertTrue("expires after exactly 1h of uptime, whatever the date says", isRemoteConfigExpired(config, clock))
    }

    @Test
    fun dateSetForwardInTheSameBootDoesNotExpireTheConfigEarly() {
        val clock = DeviceClock()
        val config = configFetchedNow(clock, HOUR)

        clock.wall += 2 * DAY
        clock.uptime = clock.uptime!! + 10 * MINUTE

        assertFalse(isRemoteConfigExpired(config, clock))
    }

    @Test
    fun smallDateChangeInTheSameBootHasNoEffect() {
        val clock = DeviceClock()
        val config = configFetchedNow(clock, HOUR)

        clock.advance(HOUR - 1)
        clock.wall -= 2 * HOUR
        assertFalse(isRemoteConfigExpired(config, clock))

        clock.advance(1)
        assertTrue(isRemoteConfigExpired(config, clock))
    }

    // ---- after a reboot: the wall clock, with the set-back check -------------------------------

    @Test
    fun afterARebootTheWallClockDecides() {
        val clock = DeviceClock()
        val config = configFetchedNow(clock, HOUR)

        clock.boot = 8
        clock.uptime = MINUTE
        clock.wall += 30 * MINUTE
        assertFalse(isRemoteConfigExpired(config, clock))

        clock.wall += 30 * MINUTE
        assertTrue(isRemoteConfigExpired(config, clock))
    }

    @Test
    fun afterARebootADateSetBackMoreThanFiveMinutesExpiresTheConfig() {
        val clock = DeviceClock()
        val config = configFetchedNow(clock, HOUR)
        clock.boot = 8
        clock.uptime = MINUTE

        clock.wall = START - 4 * MINUTE
        assertFalse("within the 5 min tolerance", isRemoteConfigExpired(config, clock))

        clock.wall = START - 10 * MINUTE
        assertTrue("fetched 10 min in the future: the clock was set back", isRemoteConfigExpired(config, clock))
    }

    @Test
    fun withoutABootCountTheWallClockDecides() {
        // Android 6.0 and older have no boot count
        val clock = DeviceClock(boot = null)
        val config = configFetchedNow(clock, HOUR)

        clock.wall -= 2 * HOUR
        clock.uptime = clock.uptime!! + 2 * HOUR

        assertTrue("set back 2h: caught by the 5 min check", isRemoteConfigExpired(config, clock))
    }

    @Test
    fun uptimeLowerThanTheAnchorMeansAReboot() {
        val clock = DeviceClock()
        val config = configFetchedNow(clock, HOUR)

        clock.uptime = MINUTE // same boot count reported, but uptime went backwards
        clock.wall += 2 * HOUR

        assertNull(config.expiryAnchor!!.elapsedSince(clock))
        assertTrue(isRemoteConfigExpired(config, clock))
    }

    @Test
    fun configsSavedWithoutAnAnchorKeepTheOldChecks() {
        val clock = DeviceClock()
        val legacy = RemoteConfig("tag", Date(START + HOUR), emptyList(), HOUR)

        assertFalse(isRemoteConfigExpired(legacy, clock))
        clock.wall = START - 2 * DAY
        assertTrue("further ahead than its lifetime and the cap", isRemoteConfigExpired(legacy, clock))
        clock.wall = START + HOUR
        assertTrue(isRemoteConfigExpired(legacy, clock))
    }

    // ---- cooldowns -------------------------------------------------------------------------------

    @Test
    fun cooldownInTheSameBootIsTimedByUptime() {
        val clock = DeviceClock()
        val anchor = TimeAnchor.now(clock)
        val until = START + 30 * MINUTE

        clock.advance(10 * MINUTE)
        clock.wall -= DAY
        assertEquals(
            "20 min left, on the new wall clock",
            clock.wall + 20 * MINUTE,
            anchor.effectiveUntil(until, clock)
        )

        clock.wall += 3 * DAY
        assertEquals(clock.wall + 20 * MINUTE, anchor.effectiveUntil(until, clock))
    }

    @Test
    fun cooldownAfterARebootUsesTheSavedWallTime() {
        val clock = DeviceClock()
        val anchor = TimeAnchor.now(clock)
        val until = START + 30 * MINUTE

        clock.boot = 8
        clock.uptime = MINUTE

        assertEquals(until, anchor.effectiveUntil(until, clock))
    }

    private companion object {
        const val START = 1_800_000_000_000L
        val MINUTE = TimeUnit.MINUTES.toMillis(1)
        val HOUR = TimeUnit.HOURS.toMillis(1)
        val DAY = TimeUnit.DAYS.toMillis(1)
    }
}
