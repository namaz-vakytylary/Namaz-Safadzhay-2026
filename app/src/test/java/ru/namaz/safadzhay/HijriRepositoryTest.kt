package ru.namaz.safadzhay

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HijriRepositoryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val january = LocalDate.of(2027, 1, 1)
    private val march = LocalDate.of(2027, 3, 1)

    private fun payload(version: Int, shift: Long = 0): JSONObject {
        val first = LocalDate.of(2026, 12, 12).plusDays(shift)
        val starts = JSONArray()
        for (index in 0..14) {
            val start = first.plusDays(index * 29L + (index + 1) / 2)
            starts.put(JSONObject()
                .put("date", start.toString())
                .put("hijriYear", 1448 + (6 + index) / 12)
                .put("hijriMonth", (6 + index) % 12 + 1))
            if (start.year > 2027) break
        }
        return JSONObject().put("schemaVersion", 1).put("year", 2027).put("version", version)
            .put("source", "Тестовые даты").put("monthStarts", starts)
    }

    private fun manifest(bytes: ByteArray, version: Int, path: String = "hijri/2027.json"): JSONObject {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        return JSONObject().put("schemaVersion", 1).put("hijri", JSONArray().put(JSONObject()
            .put("year", 2027).put("version", version).put("path", path).put("bytes", bytes.size).put("sha256", sha)))
    }

    @Test fun publishesAHijriRevisionAndRestoresItOfflineWithoutCrossingGregorianCoverage() {
        var response = payload(1).toString().toByteArray()
        var downloads = 0
        val repo = HijriRepository(app) { url, limit ->
            assertEquals(ScheduleRepository.BASE_URL + "hijri/2027.json", url)
            assertEquals(response.size, limit)
            downloads++
            response
        }
        repo.sync(manifest(response, 1), setOf(2027))
        assertEquals(HijriDate(21, 7, 1448), repo.day(january))
        assertEquals(HijriDate(21, 9, 1448), repo.day(march))
        assertNull(repo.day(january.minusDays(1)))
        assertNotNull(repo.day(january.plusYears(1).minusDays(1)))
        assertNull(repo.day(january.plusYears(1)))

        response = payload(2, 1).toString().toByteArray()
        repo.sync(manifest(response, 2), setOf(2027))
        repo.sync(manifest(response, 2), setOf(2027))
        assertEquals(2, downloads)
        assertEquals(HijriDate(20, 7, 1448), repo.day(january))

        val offline = HijriRepository(app) { _, _ -> error("Offline cache must not use the network") }
        offline.loadSaved()
        assertEquals(repo.day(january), offline.day(january))
    }

    @Test fun rejectedUpdatesKeepThePreviouslyVerifiedCalendar() {
        var response = payload(2).toString().toByteArray()
        val repo = HijriRepository(app) { _, _ -> response }
        repo.sync(manifest(response, 2), setOf(2027))
        val before = repo.day(january)
        assertNotNull(before)
        response = payload(1, 1).toString().toByteArray()
        repo.sync(manifest(response, 1), setOf(2027))
        response = payload(2, 1).toString().toByteArray()
        repo.sync(manifest(response, 2), setOf(2027))
        response = payload(3, 1).toString().toByteArray()
        val valid = manifest(response, 3)
        repo.sync(manifest(response, 3, "hijri/../2027.json"), setOf(2027))
        response = response.toString(Charsets.UTF_8).replace("Тестовые даты", "Другие данные").toByteArray()
        repo.sync(valid, setOf(2027))
        val invalidMonth = payload(3)
        invalidMonth.getJSONArray("monthStarts").getJSONObject(2).put("hijriMonth", 8)
        response = invalidMonth.toString().toByteArray()
        repo.sync(manifest(response, 3), setOf(2027))
        val invalidLength = payload(3)
        invalidLength.getJSONArray("monthStarts").getJSONObject(2).put("date", "2027-02-10")
        response = invalidLength.toString().toByteArray()
        repo.sync(manifest(response, 3), setOf(2027))
        repo.sync(JSONObject().put("schemaVersion", 1), setOf(2027))
        assertEquals(before, repo.day(january))
        val reopened = HijriRepository(app)
        reopened.loadSaved()
        assertEquals(before, reopened.day(january))
    }
}
