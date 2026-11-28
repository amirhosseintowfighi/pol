package studio.virgule.pol.android.common

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The last connection events, for the "Connection log" card that people can screenshot when something doesn't
 * connect. Memory only, never written to disk or sent anywhere, cleared when the app stops.
 *
 * Entries are static descriptions with numeric status codes, under the same rule as [SafeLog]: never phone numbers,
 * message text, names, keys, pairing codes or device addresses.
 */
object LinkLog {
    private const val MAX = 60
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries

    @Synchronized
    fun add(msg: String) {
        val line = fmt.format(Date()) + "  " + msg
        _entries.value = (_entries.value + line).takeLast(MAX)
        SafeLog.w("link", msg)
    }

    @Synchronized
    fun clear() { _entries.value = emptyList() }
}
