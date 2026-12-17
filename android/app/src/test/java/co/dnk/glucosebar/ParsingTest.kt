package co.dnk.glucosebar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class ParsingTest {
    private fun check(s: String) = assertEquals(s, OffsetDateTime.parse(s).toInstant(), parseInstant(s))

    @Test
    fun matchesTheStandardParserOnEveryDay() {
        val form = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'+00:00'").withZone(ZoneOffset.UTC)
        var t = Instant.parse("1999-12-30T00:00:07Z")
        while (t < Instant.parse("2101-01-02T00:00:00Z")) {
            val s = form.format(t)
            assertEquals(s, t, parseInstant(s))
            t = t.plusSeconds(86_400 + 3_599)
        }
    }

    @Test
    fun otherFormsStillWork() {
        listOf("2026-10-22T08:15:00.123456+00:00", "2026-10-22T08:15:00+09:00", "2026-10-22T08:15:00Z", "2028-02-29T23:59:59+00:00",
            "1969-12-31T23:59:59+00:00").forEach(::check)
    }

    @Test
    fun nonsenseIsRefused() {
        listOf("2026-02-30T08:15:00+00:00", "2026-13-01T08:15:00+00:00", "2026-10-22T24:15:00+00:00", "2026-1a-22T08:15:00+00:00", "").forEach {
            assertThrows(it, DateTimeException::class.java) { parseInstant(it) }
        }
    }

    @Test
    fun photosKeepEnoughPixels() {
        assertEquals(1, sampleSize(300, 200, 160))
        assertEquals(4, sampleSize(1568, 1176, 160))
        assertEquals(1, sampleSize(1568, 1176, 900))
        assertEquals(1, sampleSize(0, 0, 160))
    }
}
