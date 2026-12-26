package com.signalguard.s24.data

import android.content.Context
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.LogLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Isolated NDJSON line codec enabling pure JVM unit tests.
 */
interface LogLineCodec {
    fun encode(entry: LogEntry): String
    fun decode(line: String): LogEntry?
}

/**
 * Default codec backed by org.json.JSONObject.
 */
class JsonLogLineCodec : LogLineCodec {
    override fun encode(entry: LogEntry): String {
        return JSONObject()
            .put(JSON_KEY_ID, entry.id)
            .put(JSON_KEY_TIMESTAMP, entry.timestampMs)
            .put(JSON_KEY_LEVEL, entry.level.name)
            .put(JSON_KEY_TAG, entry.tag)
            .put(JSON_KEY_MESSAGE, entry.message)
            .toString()
    }

    override fun decode(line: String): LogEntry? {
        return try {
            val json = JSONObject(line)
            val levelName = json.optString(JSON_KEY_LEVEL, LogLevel.INFO.name)
            val level = LogLevel.entries.firstOrNull { it.name == levelName } ?: LogLevel.INFO
            LogEntry(
                id = json.optLong(JSON_KEY_ID, 0L),
                timestampMs = json.optLong(JSON_KEY_TIMESTAMP, 0L),
                level = level,
                tag = json.optString(JSON_KEY_TAG, "CellWatch"),
                message = json.optString(JSON_KEY_MESSAGE, "")
            )
        } catch (_: JSONException) {
            null
        }
    }

    private companion object {
        const val JSON_KEY_ID = "id"
        const val JSON_KEY_TIMESTAMP = "ts"
        const val JSON_KEY_LEVEL = "level"
        const val JSON_KEY_TAG = "tag"
        const val JSON_KEY_MESSAGE = "msg"
    }
}

/**
 * Structured logger with a 500-entry in-memory ring buffer, reactive StateFlow,
 * and asynchronous rotating NDJSON persistence (256 KB x 2 = 512 KB max disk).
 *
 * Startup ID consistency:
 * - All `nextId` allocations happen strictly under `synchronized(lock)`.
 * - Entries logged before `loadPersistedEntries()` finishes are buffered in
 *   `pendingPreLoadEntries` and persisted only after final reindexing, ensuring
 *   unique, monotonic IDs consistent between memory and disk.
 */
class EventLogger(
    private val logsDir: File,
    private val codec: LogLineCodec = JsonLogLineCodec(),
    startAsyncLoad: Boolean = true
) {

    constructor(context: Context) : this(
        logsDir = File(context.applicationContext.filesDir, LOG_DIR_NAME),
        codec = JsonLogLineCodec(),
        startAsyncLoad = true
    )

    private val currentFile = File(logsDir, LOG_FILE_NAME)
    private val backupFile = File(logsDir, LOG_BACKUP_FILE_NAME)

    private val lock = Any()
    private val ringBuffer = ArrayDeque<LogEntry>(MAX_MEMORY_ENTRIES)
    private val pendingPreLoadEntries = mutableListOf<LogEntry>()
    private var nextId = 1L
    private var clearGeneration = 0L
    private var initialLoadDone = false

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "CellWatch-EventLogger").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    init {
        if (startAsyncLoad) {
            scheduleInitialLoad()
        } else {
            synchronized(lock) {
                initialLoadDone = true
            }
        }
    }

    internal fun scheduleInitialLoad() {
        val generationAtStart = synchronized(lock) {
            initialLoadDone = false
            clearGeneration
        }
        ioExecutor.execute {
            loadPersistedEntries(generationAtStart)
        }
    }

    internal fun awaitIdle(timeoutMs: Long = 5_000L): Boolean {
        val latch = CountDownLatch(1)
        ioExecutor.execute { latch.countDown() }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    internal fun shutdown() {
        ioExecutor.shutdown()
    }

    fun log(level: LogLevel, tag: String, message: String) {
        val entry: LogEntry
        val generation: Long
        val shouldQueueDiskWrite: Boolean

        synchronized(lock) {
            entry = LogEntry(
                id = nextId++,
                timestampMs = System.currentTimeMillis(),
                level = level,
                tag = tag,
                message = message
            )
            appendToRingBufferLocked(entry)
            _entries.value = ringBuffer.toList()
            generation = clearGeneration
            if (!initialLoadDone) {
                pendingPreLoadEntries.add(entry)
                shouldQueueDiskWrite = false
            } else {
                shouldQueueDiskWrite = true
            }
        }

        if (shouldQueueDiskWrite) {
            ioExecutor.execute {
                val stillValid = synchronized(lock) { clearGeneration == generation }
                if (stillValid) {
                    appendEntryToDisk(entry)
                }
            }
        }
    }

    fun debug(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)

    fun info(tag: String, message: String) = log(LogLevel.INFO, tag, message)

    fun warn(tag: String, message: String) = log(LogLevel.WARN, tag, message)

    fun error(tag: String, message: String) = log(LogLevel.ERROR, tag, message)

    fun recovery(tag: String, message: String) = log(LogLevel.RECOVERY, tag, message)

    fun exportAsText(): String {
        val snapshot = synchronized(lock) { ringBuffer.toList() }
        if (snapshot.isEmpty()) {
            return "CellWatch - No log entries available."
        }
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder(snapshot.size * 96)
        sb.appendLine("CellWatch - Log Export (${snapshot.size} entries)")
        sb.appendLine("------------------------------------------------------------")
        for (entry in snapshot) {
            val ts = formatter.format(Date(entry.timestampMs))
            sb.append('[')
                .append(ts)
                .append("] [")
                .append(entry.level.name)
                .append("] [")
                .append(entry.tag)
                .append("] ")
                .appendLine(entry.message)
        }
        return sb.toString()
    }

    fun clear() {
        synchronized(lock) {
            clearGeneration++
            initialLoadDone = true
            pendingPreLoadEntries.clear()
            ringBuffer.clear()
            nextId = 1L
            _entries.value = emptyList()
        }
        ioExecutor.execute {
            try {
                if (currentFile.exists()) currentFile.delete()
                if (backupFile.exists()) backupFile.delete()
            } catch (_: SecurityException) {
                // Ignore deletion failure without crashing the watchdog.
            }
        }
    }

    private fun appendToRingBufferLocked(entry: LogEntry) {
        while (ringBuffer.size >= MAX_MEMORY_ENTRIES) {
            ringBuffer.removeFirst()
        }
        ringBuffer.addLast(entry)
    }

    private fun loadPersistedEntries(generationAtStart: Long) {
        val loaded = mutableListOf<LogEntry>()
        readEntriesFromFile(backupFile, loaded)
        readEntriesFromFile(currentFile, loaded)

        val trimmed = if (loaded.size > MAX_MEMORY_ENTRIES) {
            loaded.subList(loaded.size - MAX_MEMORY_ENTRIES, loaded.size)
        } else {
            loaded
        }

        val maxLoadedId = loaded.maxOfOrNull { it.id } ?: 0L
        val entriesToPersist: List<LogEntry>

        synchronized(lock) {
            if (clearGeneration != generationAtStart) return

            initialLoadDone = true
            val preLoad = pendingPreLoadEntries.toList()
            pendingPreLoadEntries.clear()

            nextId = maxLoadedId + 1L
            val reindexedPreLoad = preLoad.map { entry ->
                entry.copy(id = nextId++)
            }

            val merged = ArrayDeque<LogEntry>(MAX_MEMORY_ENTRIES)
            for (entry in trimmed) {
                while (merged.size >= MAX_MEMORY_ENTRIES) {
                    merged.removeFirst()
                }
                merged.addLast(entry)
            }
            for (entry in reindexedPreLoad) {
                while (merged.size >= MAX_MEMORY_ENTRIES) {
                    merged.removeFirst()
                }
                merged.addLast(entry)
            }

            ringBuffer.clear()
            ringBuffer.addAll(merged)
            _entries.value = ringBuffer.toList()
            entriesToPersist = reindexedPreLoad
        }

        for (entry in entriesToPersist) {
            val stillValid = synchronized(lock) { clearGeneration == generationAtStart }
            if (!stillValid) return
            appendEntryToDisk(entry)
        }
    }

    private fun readEntriesFromFile(file: File, target: MutableList<LogEntry>) {
        if (!file.exists() || !file.isFile) return
        try {
            BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (line.isNotBlank()) {
                        codec.decode(line)?.let(target::add)
                    }
                    line = reader.readLine()
                }
            }
        } catch (_: IOException) {
            // Read failure must not disrupt app startup.
        } catch (_: SecurityException) {
            // Ignore storage permission errors.
        }
    }

    private fun appendEntryToDisk(entry: LogEntry) {
        try {
            if (!logsDir.exists() && !logsDir.mkdirs()) {
                return
            }
            val serialized = codec.encode(entry) + "\n"
            val serializedBytes = serialized.toByteArray(StandardCharsets.UTF_8).size.toLong()
            if (currentFile.exists() && currentFile.length() + serializedBytes > MAX_FILE_BYTES) {
                rotateLogFile()
            }
            BufferedWriter(
                OutputStreamWriter(FileOutputStream(currentFile, true), StandardCharsets.UTF_8)
            ).use { writer ->
                writer.write(serialized)
                writer.flush()
            }
        } catch (_: IOException) {
            // Never crash the watchdog on disk I/O errors.
        } catch (_: SecurityException) {
            // Ignore file security exceptions.
        } catch (_: JSONException) {
            // Ignore isolated serialization failures.
        }
    }

    private fun rotateLogFile() {
        try {
            if (backupFile.exists()) {
                backupFile.delete()
            }
            if (currentFile.exists()) {
                val renamed = currentFile.renameTo(backupFile)
                if (!renamed) {
                    currentFile.copyTo(backupFile, overwrite = true)
                    currentFile.delete()
                }
            }
        } catch (_: IOException) {
            // Ignore rotation failure.
        } catch (_: SecurityException) {
            // Ignore rotation permission errors.
        }
    }

    companion object {
        const val MAX_MEMORY_ENTRIES = 500
        const val MAX_FILE_BYTES = 256L * 1024L
        const val LOG_DIR_NAME = "logs"
        const val LOG_FILE_NAME = "signalguard.ndjson"
        const val LOG_BACKUP_FILE_NAME = "signalguard.ndjson.old"
    }
}
