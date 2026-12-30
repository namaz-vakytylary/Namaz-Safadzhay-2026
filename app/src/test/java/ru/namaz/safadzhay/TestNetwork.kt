package ru.namaz.safadzhay

import android.content.Context
import android.net.ConnectivityManager
import org.robolectric.Shadows.shadowOf

internal object TestNetwork {
    fun published(context: Context) {
        val manifest = org.json.JSONObject(javaClass.getResourceAsStream("/schedules/manifest.json")!!.bufferedReader().use { it.readText() })
        val original = javaClass.getResourceAsStream("/schedules/2026.json")!!.use { it.readBytes() }
        val payloads = mutableMapOf("2026.json" to original)
        // Keep the actual 2026 fixture for historical receiver assertions.
        // Generate only test data for the real current year when 2026 no longer
        // covers the UI date. This is never included in the application APK.
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/Moscow"))
        if (today.year != 2026 || today.monthValue < 8) {
            val year = today.year
            val start = java.time.LocalDate.of(year, 1, 1)
            val end = start.plusYears(1).minusDays(1)
            val cities = org.json.JSONArray()
            for ((city, fajr) in listOf("safadzhay" to "05:30", "moscow" to "05:45")) {
                val days = org.json.JSONArray()
                var date = start
                while (!date.isAfter(end)) {
                    days.put(org.json.JSONObject().put("date", date.toString()).put("fajr", fajr)
                        .put("zuhr", "12:00").put("asr", "15:00").put("maghrib", "18:00").put("isha", "20:00"))
                    date = date.plusDays(1)
                }
                cities.put(org.json.JSONObject().put("id", city).put("timeZone", "Europe/Moscow").put("days", days))
            }
            val payload = org.json.JSONObject().put("schemaVersion", 1).put("year", year).put("version", 1)
                .put("coverage", org.json.JSONObject().put("from", start.toString()).put("to", end.toString()).put("completeYear", true))
                .put("cities", cities).toString().toByteArray()
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 255) }
            val entries = if (year == 2026) org.json.JSONArray() else manifest.getJSONArray("schedules")
            entries.put(org.json.JSONObject().put("year", year).put("version", 1).put("path", "$year.json")
                .put("dateFrom", start.toString()).put("dateTo", end.toString()).put("completeYear", true)
                .put("daysPerCity", start.lengthOfYear()).put("cityIds", org.json.JSONArray().put("safadzhay").put("moscow"))
                .put("bytes", payload.size).put("sha256", sha))
            manifest.put("schedules", entries)
            payloads["$year.json"] = payload
        }
        val repo = ScheduleRepository(context, { url, _ ->
            val path = url.removePrefix(ScheduleRepository.BASE_URL)
            if (path == "manifest.json") manifest.toString().toByteArray() else payloads.getValue(path)
        }, currentYear = { 2026 })
        check(repo.sync(true).successful)
        org.robolectric.util.ReflectionHelpers.setStaticField(ScheduleRepository::class.java, "instance", repo)
    }
    fun installDay(repo: ScheduleRepository, day: PrayerDay) {
        val date = java.time.LocalDate.parse(day.date)
        val root = org.json.JSONObject().put("schemaVersion", 1).put("year", date.year).put("version", 1)
            .put("coverage", org.json.JSONObject().put("from", day.date).put("to", day.date).put("completeYear", false))
            .put("cities", org.json.JSONArray().put(org.json.JSONObject().put("id", "safadzhay").put("timeZone", "Europe/Moscow")
                .put("days", org.json.JSONArray().put(org.json.JSONObject().put("date", day.date).put("fajr", day.fajr)
                    .put("zuhr", day.zuhr).put("asr", day.asr).put("maghrib", day.maghrib).put("isha", day.isha)))))
        val bytes = root.toString().toByteArray()
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val manifest = org.json.JSONObject().put("schemaVersion", 1).put("schedules", org.json.JSONArray().put(
            org.json.JSONObject().put("year", date.year).put("version", 1).put("path", "${date.year}.json")
                .put("dateFrom", day.date).put("dateTo", day.date).put("completeYear", false).put("daysPerCity", 1)
                .put("cityIds", org.json.JSONArray().put("safadzhay")).put("bytes", bytes.size).put("sha256", sha)))
        val entry = ScheduleRepository.parseManifest(manifest.toString().toByteArray()).single()
        val bundle = ScheduleRepository.parseBundle(entry, bytes)
        org.robolectric.util.ReflectionHelpers.setField(repo, "bundles", mapOf(date.year to bundle))
    }
    fun offline(context: Context) {
        shadowOf(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).setActiveNetworkInfo(null)
    }
}
