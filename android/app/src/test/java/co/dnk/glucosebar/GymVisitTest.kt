package co.dnk.glucosebar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class GymVisitTest {
    private fun at(time: String) = Instant.parse("2026-12-30T${if (time.length == 5) "$time:00" else time}Z")
    private fun visit(start: String, end: String) = GymVisit(at(start), at(end))
    /** The app open from one time to another. */
    private fun used(vararg times: Pair<String, String>) =
        times.flatMap { listOf(AppMoment(at(it.first), true), AppMoment(at(it.second), false)) }

    /** As Butfit was used on a real visit: in and out of the app when arriving and leaving, then looked at from home. */
    private val real = used(
        "19:45:06" to "19:45:07", "19:45:08" to "19:45:41", "19:46:43" to "19:47:07",
        "20:49:20" to "20:49:34", "20:49:34" to "20:49:58", "20:50:29" to "20:50:49", "20:51:06" to "20:51:07",
    )

    @Test fun findsTheTimeBetweenArrivingAndLeaving() {
        assertEquals(visit("19:47:07", "20:49:20"), gymVisit(real, null))
        assertEquals(62, gymVisit(real, null)!!.minutes)
    }

    @Test fun lookingAtTheAppAfterwardsIsNoSecondWorkout() {
        val later = real + AppMoment(at("21:18:39"), true)
        assertEquals(visit("19:47:07", "20:49:20"), gymVisit(later, null))
        assertNull(gymVisit(later, visit("19:47:07", "20:49:20")))
    }

    @Test fun asksOnce() = assertNull(gymVisit(real, visit("19:47:07", "20:49:20")))

    @Test fun lookingAtTheAppBeforehandGivesWayToTheWorkout() {
        val before = used("18:50" to "18:51") + real
        assertEquals(visit("19:47:07", "20:49:20"), gymVisit(before, null))
        assertEquals(visit("19:47:07", "20:49:20"), gymVisit(before, visit("18:51", "19:45:06")))
    }

    @Test fun nothingWhileStillThereOrWhenTooShortOrTooLong() {
        assertNull(gymVisit(emptyList(), null))
        assertNull(gymVisit(used("10:00" to "10:01"), null))
        assertNull(gymVisit(used("10:00" to "10:01", "10:15" to "10:16"), null))
        assertNull(gymVisit(used("10:00" to "10:01", "14:00" to "14:01"), null))
    }

    @Test fun asksAgainForAnotherVisitThatDay() {
        val twice = used("08:00" to "08:01", "09:01" to "09:02") + real
        assertEquals(visit("19:47:07", "20:49:20"), gymVisit(twice, visit("08:01", "09:01")))
    }

    @Test fun anOlderVisitIsNotAskedAboutAgain() {
        val twice = used("08:00" to "08:01", "10:01" to "10:02") + real
        assertNull(gymVisit(twice, visit("19:47:07", "20:49:20")))
    }
}
