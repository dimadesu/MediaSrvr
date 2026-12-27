package com.dimadesu.mediasrvr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class LogViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun readTailLines_missingFile_returnsEmptyList() {
        val missing = File(tempFolder.root, "does-not-exist.log")
        assertEquals(emptyList<String>(), LogViewModel.readTailLines(missing, maxLines = 10))
    }

    @Test
    fun readTailLines_trimsSkipsBlanksCollapsesWhitespaceAndKeepsTail() {
        val logFile = tempFolder.newFile("nms.log")
        logFile.writeText(
            """
            
              line   1
            
            line	2   with   tabs
            line 3
            line 4
            """.trimIndent()
        )

        val result = LogViewModel.readTailLines(logFile, maxLines = 2)
        assertEquals(listOf("line 3", "line 4"), result)

        val all = LogViewModel.readTailLines(logFile, maxLines = 10)
        assertEquals(listOf("line 1", "line 2 with tabs", "line 3", "line 4"), all)
    }

    @Test
    fun poller_stopCancelsPreviousJobAndDoesNotLeakDuplicatesOnRestart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val readCount = AtomicInteger(0)
            var firstPollDone = CompletableDeferred<Unit>()
            val poller = LogPoller(
                scope = scope,
                dispatcher = Dispatchers.Default,
                readLines = {
                    val count = readCount.incrementAndGet()
                    firstPollDone.complete(Unit)
                    listOf("poll-$count")
                },
                onLines = {}
            )

            // Simulate 3 orientation changes (start -> stop -> start -> stop -> start -> stop)
            repeat(3) {
                firstPollDone = CompletableDeferred()
                poller.start(intervalMs = 10_000L)
                assertTrue(poller.isPolling)
                firstPollDone.await()
                poller.stop()
                assertFalse(poller.isPolling)
            }

            // Wait briefly after final stop; no leaked loop should continue reading
            val countAfterStop = readCount.get()
            delay(50L)
            assertEquals(countAfterStop, readCount.get())

            // Start once more with a short interval and verify only one loop runs
            val activeReads = AtomicInteger(0)
            val singlePoller = LogPoller(
                scope = scope,
                dispatcher = Dispatchers.Default,
                readLines = {
                    activeReads.incrementAndGet()
                    emptyList()
                },
                onLines = {}
            )
            singlePoller.start(intervalMs = 40L)
            singlePoller.start(intervalMs = 40L) // duplicate start is a no-op
            delay(100L)
            singlePoller.stop()
            val afterStop = activeReads.get()
            assertTrue("Expected at least 1 read, got $afterStop", afterStop >= 1)
            assertTrue("Expected single poller (<= 5 reads in 100ms), got $afterStop", afterStop <= 5)
            delay(80L)
            assertEquals("Leaked coroutine kept polling after stop()", afterStop, activeReads.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun poller_emitsErrorMessageWhenReadThrows() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val emitted = CompletableDeferred<List<String>>()
            val poller = LogPoller(
                scope = scope,
                dispatcher = Dispatchers.Default,
                readLines = { throw IllegalStateException("disk error") },
                onLines = { emitted.complete(it) }
            )

            poller.start(intervalMs = 10_000L)
            val result = emitted.await()
            poller.stop()

            assertEquals(1, result.size)
            assertTrue(result[0].contains("IllegalStateException"))
            assertTrue(result[0].contains("disk error"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun poller_concurrentStartAndStop_neverLeaksMultipleJobs() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val activeReaders = AtomicInteger(0)
            val maxConcurrentReaders = AtomicInteger(0)
            val poller = LogPoller(
                scope = scope,
                dispatcher = Dispatchers.Default,
                readLines = {
                    val current = activeReaders.incrementAndGet()
                    maxConcurrentReaders.updateAndGet { prev -> maxOf(prev, current) }
                    Thread.sleep(5L)
                    activeReaders.decrementAndGet()
                    emptyList()
                },
                onLines = {}
            )

            // Hammer start() concurrently from multiple threads: at most one job may launch
            val threads = (1..8).map {
                Thread {
                    repeat(25) {
                        poller.start(intervalMs = 10L)
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }

            delay(40L)
            poller.stop()
            assertFalse(poller.isPolling)
            assertEquals("Expected at most 1 concurrent poll job", 1, maxConcurrentReaders.get())
        } finally {
            scope.cancel()
        }
    }
}
