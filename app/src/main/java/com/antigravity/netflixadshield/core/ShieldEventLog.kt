package com.antigravity.netflixadshield.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe pure Kotlin ring buffer retaining the most recent shield/watchdog events
 * (newest first) for quick on-device root-cause diagnosis.
 */
class ShieldEventBuffer(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    private val entries = ArrayDeque<String>(maxEntries)

    @Synchronized
    fun record(tag: String, detail: String? = null, timestampLabel: String? = null): String {
        val cleanTag = tag.trim().ifEmpty { "EVENT" }
        val body = if (detail.isNullOrBlank()) cleanTag else "$cleanTag(${detail.trim()})"
        val line = if (timestampLabel.isNullOrBlank()) body else "${timestampLabel.trim()} $body"
        entries.addFirst(line)
        while (entries.size > maxEntries) {
            entries.removeLast()
        }
        return line
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun format(emptyPlaceholder: String = DEFAULT_EMPTY_PLACEHOLDER): String {
        return if (entries.isEmpty()) emptyPlaceholder else entries.joinToString("\n")
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 5
        const val DEFAULT_EMPTY_PLACEHOLDER = "まだイベントはありません"
    }
}

/**
 * Process-wide event log exposing the latest 5 state-transition / dismissal reasons
 * to both services and MainActivity.
 */
object ShieldEventLog {

    private val buffer = ShieldEventBuffer(maxEntries = ShieldEventBuffer.DEFAULT_MAX_ENTRIES)
    private val _eventsFlow = MutableStateFlow<List<String>>(emptyList())
    val eventsFlow: StateFlow<List<String>> = _eventsFlow.asStateFlow()

    fun record(tag: String, detail: String? = null) {
        val ts = synchronized(TIME_FORMAT) {
            TIME_FORMAT.format(Date())
        }
        buffer.record(tag = tag, detail = detail, timestampLabel = ts)
        _eventsFlow.value = buffer.snapshot()
    }

    fun snapshot(): List<String> = buffer.snapshot()

    fun format(emptyPlaceholder: String = ShieldEventBuffer.DEFAULT_EMPTY_PLACEHOLDER): String {
        return buffer.format(emptyPlaceholder)
    }

    fun clear() {
        buffer.clear()
        _eventsFlow.value = emptyList()
    }

    private val TIME_FORMAT = SimpleDateFormat("HH:mm:ss", Locale.US)
}
