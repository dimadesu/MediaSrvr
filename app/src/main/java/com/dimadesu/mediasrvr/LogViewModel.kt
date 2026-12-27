package com.dimadesu.mediasrvr

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class LogViewModel(application: Application) : AndroidViewModel(application) {
    private val _lines = MutableLiveData<List<String>>(emptyList())
    val lines: LiveData<List<String>> = _lines

    @Volatile
    private var maxLines: Int = DEFAULT_MAX_LINES

    private val poller = LogPoller(
        scope = viewModelScope,
        dispatcher = Dispatchers.IO,
        readLines = {
            val logDir = getApplication<Application>().filesDir.absolutePath + "/nodejs-project"
            readTailLines(File("$logDir/nms.log"), maxLines)
        },
        onLines = { _lines.postValue(it) }
    )

    fun startPolling(intervalMs: Long = 1000L, maxLines: Int = DEFAULT_MAX_LINES) {
        this.maxLines = maxLines
        poller.start(intervalMs)
    }

    fun stopPolling() {
        poller.stop()
    }

    companion object {
        private const val DEFAULT_MAX_LINES = 10
        private val WHITESPACE_REGEX = Regex("\\s+")

        internal fun readTailLines(logFile: File, maxLines: Int = DEFAULT_MAX_LINES): List<String> {
            if (!logFile.exists()) return emptyList()
            val tail = ArrayDeque<String>()
            logFile.bufferedReader().use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    val trimmed = line?.trim().orEmpty()
                    if (trimmed.isEmpty()) continue
                    val singleLine = trimmed.replace(WHITESPACE_REGEX, " ")
                    tail.addLast(singleLine)
                    if (tail.size > maxLines) tail.removeFirst()
                }
            }
            return ArrayList(tail)
        }
    }
}

internal class LogPoller(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val readLines: () -> List<String>,
    private val onLines: (List<String>) -> Unit,
) {
    private val lock = Any()
    private var pollJob: Job? = null

    val isPolling: Boolean
        get() = synchronized(lock) { pollJob?.isActive == true }

    fun start(intervalMs: Long = 1000L) {
        synchronized(lock) {
            if (pollJob?.isActive == true) return
            pollJob = scope.launch(dispatcher) {
                while (isActive) {
                    try {
                        onLines(readLines())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onLines(listOf(e.toString()))
                    }
                    delay(intervalMs)
                }
            }
        }
    }

    fun stop() {
        val jobToCancel = synchronized(lock) {
            val current = pollJob
            pollJob = null
            current
        }
        jobToCancel?.cancel()
    }
}
