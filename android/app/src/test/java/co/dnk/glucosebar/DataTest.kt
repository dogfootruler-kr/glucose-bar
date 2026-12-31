package co.dnk.glucosebar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class DataTest {
    private val now = Instant.now()
    private fun entry(id: Int, minutesAgo: Long, units: Double, type: String = "rapid") =
        GlucoseEvent(id, now.minusSeconds(minutesAgo * 60), "insulin", units = units, insulinType = type)

    @Test fun addingAnEntryPutsItInOrderAndReplacesTheOldOne() {
        val d = Data(state = ServerState(events = listOf(entry(1, 60, 2.0))), entries = listOf(entry(1, 60, 2.0), entry(2, 10, 3.0)))
        val added = d.with(entry(3, 30, 4.0))
        assertEquals(listOf(1, 3, 2), added.entries.map { it.id })
        assertEquals(listOf(1, 3), added.state!!.events.map { it.id })
        val changed = added.with(entry(1, 5, 9.0))
        assertEquals(listOf(3, 2, 1), changed.entries.map { it.id })
        assertEquals(9.0, changed.entry(1)!!.units!!, 0.0)
        assertNull(changed.without(1).entry(1))
    }

    @Test fun recentUnitsAreOfOneTypeNewestFirstWithoutRepeats() {
        val d = Data(entries = listOf(entry(1, 90, 2.0), entry(2, 80, 18.0, "long"), entry(3, 70, 4.5), entry(4, 60, 2.0)))
        assertEquals(listOf(2.0, 4.5), d.recentUnits("rapid"))
        assertEquals(listOf(18.0), d.recentUnits("long"))
    }

    @Test fun anOldForecastIsNotShown() {
        fun data(minutesAgo: Long): Data {
            val t = now.minusSeconds(minutesAgo * 60)
            return Data(state = ServerState(reading = Reading(80, timestamp = t),
                forecast = Forecast(-1.0, 80, t, listOf(Point(50, t.plusSeconds(1800))))))
        }
        assertNotNull(data(2).headingLow(Settings()))
        assertEquals(50, data(2).in30(Settings()))
        assertNull(data(90).headingLow(Settings()))
        assertNull(data(90).in30(Settings()))
    }

    @Test fun savedAnswersReadBackAsWritten() {
        val dir = Files.createTempDirectory("answers").toFile()
        val file = File(dir, "photo")
        assertNull(SavedAnswer.read(file))
        val body = byteArrayOf(10, 0, -1, 10, 13)  // a body may hold line ends itself
        SavedAnswer("http://server/photos/1", "\"tag\"", body).write(file)
        val read = SavedAnswer.read(file)!!
        assertEquals("http://server/photos/1", read.url)
        assertEquals("\"tag\"", read.etag)
        assertArrayEquals(body, read.body)
        file.writeText("cut off")
        assertNull(SavedAnswer.read(file))
        dir.deleteRecursively()
    }

    @Test fun recentSessionsAreOneOfEachKind() {
        fun e(id: Int, minutes: Double, intensity: String = "moderate", activity: String = "walk") =
            GlucoseEvent(id, now.minusSeconds(86_400L * (10 - id)), "exercise", activity = activity, minutes = minutes, intensity = intensity)
        val list = Data(entries = listOf(e(1, 30.0, activity = "run"), e(2, 45.0), e(3, 43.0), e(4, 45.0, "hard"), e(5, 2.0))).recentSessions()
        assertEquals(listOf("hard" to 45.0, "moderate" to 45.0, "moderate" to 30.0), list.map { it.intensity to it.minutes })
    }

    @Test fun foodTodayAddsUpTodaysMeals() {
        val noon = java.time.LocalDate.now().atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant()
        val lunch = GlucoseEvent(1, noon, "meal", carbs = 60.0, calories = 650.0, protein = 30.0, fat = 20.0)
        val d = Data(entries = listOf(lunch.copy(id = 0, timestamp = noon.minusSeconds(86_400)), lunch,
            GlucoseEvent(2, noon, "meal", carbs = 15.0), entry(3, 0, 4.0)))
        assertEquals(FoodTotal(meals = 2, missing = 1, calories = 650.0, protein = 30.0, fat = 20.0, carbs = 75.0), d.foodToday())
    }

    @Test fun estimatesFromBeforeCaloriesStillRead() {
        val old = """{"description":"Toast","items":[{"name":"Bread","carbs":30}],"carbs":30,"confidence":"high","note":null}"""
        val e = Store.json.decodeFromString<MealEstimate>(old)
        assertNull(e.calories)
        assertEquals("30 g carbs", e.items[0].amounts)
    }

    @Test fun typedAmounts() {
        assertEquals(22.0, parseAmount("22", 100.0)!!, 0.0)
        assertEquals(4.5, parseAmount(" 4,5", 100.0)!!, 0.0)
        assertEquals(4.0, parseAmount("4.", 100.0)!!, 0.0)
        for (bad in listOf("", ".", "-3", "1e1", "NaN", "2.2.2", "220")) assertNull(bad, parseAmount(bad, 100.0))
    }

    @Test fun aLostAnswerIsNotCalledUnsaved() {
        assertEquals("Not saved: No such entry", saveProblem(ServerError("No such entry")))
        assertEquals("Not saved: refused", saveProblem(java.net.ConnectException("refused")))
        assertEquals("Not saved: failed to connect to /1.2.3.4", saveProblem(java.net.SocketTimeoutException("failed to connect to /1.2.3.4")))
        for (e in listOf(java.net.SocketTimeoutException("Read timed out"), java.io.IOException("unexpected end of stream"))) {
            assertEquals(true, "may have been saved" in saveProblem(e))
        }
    }

    @Test fun ages() {
        assertEquals("just now", ago(now.minusSeconds(30), now))
        assertEquals("5 min ago", ago(now.minusSeconds(330), now))
        assertEquals("2 h 10 min ago", ago(now.minusSeconds(130 * 60), now))
    }

    @Test fun theOpenScreensAreRemembered() {
        val stack = listOf(Page(0, Screen.Home), Page(1, Screen.Journal), Page(2, Screen.Detail(7)), Page(3, Screen.Entry(7)), Page(4, Screen.Entry()))
        val json = kotlinx.serialization.json.Json
        assertEquals(stack, json.decodeFromString<List<Page>>(json.encodeToString(stack)))
    }
}
