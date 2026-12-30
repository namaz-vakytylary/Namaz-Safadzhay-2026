package ru.namaz.safadzhay

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal data class HijriDate(val day: Int, val month: Int, val year: Int)

/** Published month starts for a Gregorian year, with a verified offline copy. */
internal class HijriRepository(
    context: Context,
    private val download: (String, Int) -> ByteArray = { url, limit ->
        RemoteTransport.download(url, limit, 8000)
    }
) {
    private val filesDir = context.filesDir
    private data class Entry(val json: JSONObject, val year: Int, val version: Int,
        val path: String, val size: Int, val sha: String)
    private data class MonthStart(val date: LocalDate, val year: Int, val month: Int)
    private data class Calendar(val entry: Entry, val starts: List<MonthStart>)

    @Volatile private var calendars: Map<Int, Calendar> = emptyMap()
    private var loaded = false

    fun day(date: LocalDate): HijriDate? {
        val start = calendars[date.year]?.starts?.lastOrNull { !it.date.isAfter(date) } ?: return null
        return HijriDate(ChronoUnit.DAYS.between(start.date, date).toInt() + 1, start.month, start.year)
    }

    @Synchronized fun loadSaved() {
        if (loaded) return
        val years = filesDir.list().orEmpty().mapNotNull { name ->
            snapshotName.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
        }.filter { it in supportedYears }.distinct()
        calendars = years.mapNotNull { year ->
            runCatching { year to readSaved(year) }.getOrNull()
        }.toMap()
        loaded = true
    }

    @Synchronized fun sync(manifest: JSONObject, years: Set<Int>) {
        loadSaved()
        val entries = runCatching {
            require(manifest.strictInt("schemaVersion") == 1)
            if (!manifest.has("hijri")) return
            val array = manifest.getJSONArray("hijri")
            require(array.length() <= supportedYears.count())
            List(array.length()) { parseEntry(array.getJSONObject(it)) }.also { list ->
                require(list.map { it.year }.distinct().size == list.size)
            }
        }.getOrElse { return }

        entries.filter { it.year in years }.forEach { entry ->
            // Activities may be recreated while the shared worker is still saving a newer snapshot.
            // Read the latest on-disk revision before attempting to replace it.
            val old = runCatching { readSaved(entry.year) }.getOrNull() ?: calendars[entry.year]
            if (old != null) {
                calendars = calendars + (entry.year to old)
                if (entry.version <= old.entry.version) return@forEach
            }
            runCatching {
                val bytes = download(ScheduleRepository.BASE_URL + entry.path, entry.size)
                val calendar = verify(entry, bytes)
                val snapshot = JSONObject().put("cacheSchemaVersion", 1).put("entry", entry.json)
                    .put("payload", bytes.toString(Charsets.UTF_8)).toString().toByteArray(Charsets.UTF_8)
                require(snapshot.size <= MAX_SNAPSHOT_SIZE)
                val file = fileFor(entry.year)
                val stream = file.startWrite()
                try {
                    stream.write(snapshot)
                    file.finishWrite(stream)
                } catch (error: Exception) {
                    file.failWrite(stream)
                    throw error
                }
                calendars = calendars + (entry.year to calendar)
            }
        }
    }

    private fun fileFor(year: Int): AtomicFile = AtomicFile(File(filesDir, "downloaded-hijri-$year.json"))

    private fun readSaved(year: Int): Calendar {
        val bytes = fileFor(year).openRead().use { readBoundedBytes(it, MAX_SNAPSHOT_SIZE) }
        val snapshot = RemoteJson.objectFrom(bytes)
        require(snapshot.strictInt("cacheSchemaVersion") == 1)
        val entry = parseEntry(snapshot.getJSONObject("entry"))
        require(entry.year == year)
        return verify(entry, snapshot.strictString("payload").toByteArray(Charsets.UTF_8))
    }

    private fun parseEntry(json: JSONObject): Entry {
        val year = json.strictInt("year")
        val version = json.strictInt("version")
        val path = json.strictString("path")
        val size = json.strictInt("bytes")
        val sha = json.strictString("sha256")
        require(year in supportedYears && version > 0 && path == "hijri/$year.json")
        require(size in 1..MAX_FILE_SIZE && sha.matches(Regex("[a-f0-9]{64}")))
        return Entry(json, year, version, path, size, sha)
    }

    private fun verify(entry: Entry, bytes: ByteArray): Calendar {
        require(bytes.size == entry.size)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        require(sha == entry.sha)
        val root = RemoteJson.objectFrom(bytes)
        require(root.strictInt("schemaVersion") == 1 && root.strictInt("year") == entry.year &&
            root.strictInt("version") == entry.version)
        val source = root.strictString("source")
        require(source.isNotBlank() && source.length <= 500)
        val array = root.getJSONArray("monthStarts")
        require(array.length() in 13..15)
        val starts = List(array.length()) { index ->
            val item = array.getJSONObject(index)
            val text = item.strictString("date")
            val date = LocalDate.parse(text)
            val hijriYear = item.strictInt("hijriYear")
            val month = item.strictInt("hijriMonth")
            require(date.toString() == text && hijriYear in 1400..1600 && month in 1..12)
            MonthStart(date, hijriYear, month)
        }
        val firstDay = LocalDate.of(entry.year, 1, 1)
        val lastDay = LocalDate.of(entry.year, 12, 31)
        require(!starts.first().date.isAfter(firstDay) && starts[1].date.isAfter(firstDay))
        require(starts.last().date.isAfter(lastDay) && !starts[starts.lastIndex - 1].date.isAfter(lastDay))
        starts.zipWithNext().forEach { (from, to) ->
            require(ChronoUnit.DAYS.between(from.date, to.date) in 29L..30L)
            require(to.year * 12 + to.month == from.year * 12 + from.month + 1)
        }
        return Calendar(entry, starts)
    }

    companion object {
        private val supportedYears = 2026..2100
        private val snapshotName = Regex("downloaded-hijri-(\\d{4})\\.json(?:\\.bak)?")
        private const val MAX_FILE_SIZE = 16 * 1024
        private const val MAX_SNAPSHOT_SIZE = 40 * 1024
    }
}
