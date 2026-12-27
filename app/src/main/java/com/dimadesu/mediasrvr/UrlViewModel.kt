package com.dimadesu.mediasrvr

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

class UrlViewModel : ViewModel() {
    private val _urls = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val urls: StateFlow<List<Pair<String, String>>> = _urls.asStateFlow()

    private var refreshJob: Job? = null

    fun refreshUrls(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ipPairsProvider: () -> List<Pair<String, String>> = RtmpUrlBuilder::getDeviceIpPairs,
    ) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(ioDispatcher) {
            _urls.value = RtmpUrlBuilder.buildRtmpUrls(ipPairsProvider())
        }
    }
}

internal object RtmpUrlBuilder {
    private const val RTMP_PORT = 1935
    private const val RTMP_PATH = "/publish/live"
    private val MOBILE_INTERFACE_REGEX = Regex("(?i).*(rmnet|ccmni|pdp|wwan|rmnet_data|rmnet_qti).*")

    fun isMobileInterface(interfaceName: String): Boolean {
        return MOBILE_INTERFACE_REGEX.matches(interfaceName)
    }

    /**
     * Build full RTMP URLs from (interface display name, IPv4) pairs.
     * Always includes localhost first, followed by each network interface entry.
     */
    fun buildRtmpUrls(ipPairs: List<Pair<String, String>>): List<Pair<String, String>> {
        val urls = ArrayList<Pair<String, String>>(ipPairs.size + 1)
        urls.add(Pair("localhost", "rtmp://localhost:$RTMP_PORT$RTMP_PATH"))
        for ((ifName, ip) in ipPairs) {
            urls.add(Pair(ifName, "rtmp://$ip:$RTMP_PORT$RTMP_PATH"))
        }
        return urls
    }

    /** Returns a list of (interface display name, IPv4 address) pairs excluding loopback and mobile data. */
    fun getDeviceIpPairs(): List<Pair<String, String>> {
        val results = mutableListOf<Pair<String, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return results
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val ifName = nif.displayName ?: nif.name ?: ""
                if (isMobileInterface(ifName)) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        results.add(Pair(ifName, host))
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return results
    }
}
