package io.github.twitterarchiver.util

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class DateUtilTest {
    @Test
    fun offsetAndFractionAreNotDiscarded() {
        assertEquals(Instant.parse("2026-01-31T16:00:00.123Z").toEpochMilli(),
            DateUtil.epochMillis("2026-02-01T00:00:00.123+08:00"))
    }

    @Test
    fun localMonthAndDayCoverBothUtcShards() {
        assertEquals(setOf("2026-01", "2026-02"),
            DateUtil.utcMonthsForLocalDate("2026-02-01", ZoneId.of("Asia/Tokyo")))
        assertEquals(setOf("2026-02", "2026-03"),
            DateUtil.utcMonthsForLocalDate("2026-02", ZoneId.of("America/Los_Angeles")))
    }
}
