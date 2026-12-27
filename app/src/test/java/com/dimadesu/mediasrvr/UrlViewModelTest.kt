package com.dimadesu.mediasrvr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlViewModelTest {

    @Test
    fun buildRtmpUrls_alwaysIncludesLocalhostFirst() {
        val urls = RtmpUrlBuilder.buildRtmpUrls(emptyList())
        assertEquals(
            listOf(Pair("localhost", "rtmp://localhost:1935/publish/live")),
            urls
        )
    }

    @Test
    fun buildRtmpUrls_formatsInterfacePairs() {
        val urls = RtmpUrlBuilder.buildRtmpUrls(
            listOf(
                Pair("wlan0", "192.168.1.42"),
                Pair("ap0", "192.168.43.1")
            )
        )
        assertEquals(
            listOf(
                Pair("localhost", "rtmp://localhost:1935/publish/live"),
                Pair("wlan0", "rtmp://192.168.1.42:1935/publish/live"),
                Pair("ap0", "rtmp://192.168.43.1:1935/publish/live"),
            ),
            urls
        )
    }

    @Test
    fun isMobileInterface_filtersCellularNamesCaseInsensitively() {
        assertTrue(RtmpUrlBuilder.isMobileInterface("rmnet_data0"))
        assertTrue(RtmpUrlBuilder.isMobileInterface("RMNET_QTI1"))
        assertTrue(RtmpUrlBuilder.isMobileInterface("ccmni0"))
        assertTrue(RtmpUrlBuilder.isMobileInterface("pdp0"))
        assertTrue(RtmpUrlBuilder.isMobileInterface("wwan0"))

        assertFalse(RtmpUrlBuilder.isMobileInterface("wlan0"))
        assertFalse(RtmpUrlBuilder.isMobileInterface("eth0"))
        assertFalse(RtmpUrlBuilder.isMobileInterface("ap0"))
    }

    @Test
    fun urlViewModel_retainsLastUrlsAcrossObserversAndUpdatesOnRefresh() = runBlocking {
        val vm = UrlViewModel()
        vm.refreshUrls(ioDispatcher = Dispatchers.Default) {
            listOf(Pair("wlan0", "192.168.0.10"))
        }

        val initial = vm.urls.first { it.isNotEmpty() }
        assertEquals(
            listOf(
                Pair("localhost", "rtmp://localhost:1935/publish/live"),
                Pair("wlan0", "rtmp://192.168.0.10:1935/publish/live")
            ),
            initial
        )
        // Synchronous value stays immediately readable by a recreated Activity before next IO completes
        assertEquals(initial, vm.urls.value)

        vm.refreshUrls(ioDispatcher = Dispatchers.Default) {
            listOf(Pair("wlan0", "192.168.0.10"), Pair("ap0", "192.168.43.1"))
        }
        val updated = vm.urls.first { it.size == 3 }
        assertEquals(Pair("ap0", "rtmp://192.168.43.1:1935/publish/live"), updated[2])
    }
}
