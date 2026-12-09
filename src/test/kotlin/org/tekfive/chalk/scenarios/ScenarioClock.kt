package org.tekfive.chalk.scenarios

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock a scenario sets by hand, so retention and expiry are tested without waiting. */
class ScenarioClock(var now: Instant) : Clock() {
    override fun instant(): Instant {
        return now
    }

    override fun getZone(): ZoneId {
        return ZoneOffset.UTC
    }

    override fun withZone(zone: ZoneId): Clock {
        return this
    }
}
