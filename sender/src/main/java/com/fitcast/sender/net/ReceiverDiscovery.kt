package com.fitcast.sender.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.fitcast.protocol.Discovery
import com.fitcast.protocol.Protocol
import com.fitcast.sender.util.FcLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

// Finds receivers two ways at once and merges the results
class ReceiverDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val found = MutableStateFlow<List<ReceiverEndpoint>>(emptyList())
    val receivers: StateFlow<List<ReceiverEndpoint>> = found.asStateFlow()
    private val searching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = searching.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var listener: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    @Volatile private var udpRunning = false
    private var udpThread: Thread? = null
    private var udpSocket: DatagramSocket? = null

    fun start() {
        startUdp()
        if (listener != null) return
        multicastLock = wifi?.createMulticastLock("FitCast-discovery")?.apply {
            setReferenceCounted(false)
            try { acquire() } catch (e: SecurityException) { FcLog.w(TAG, "No multicast lock", e) }
        }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                FcLog.i(TAG, "Discovery started")
                searching.value = true
            }

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                FcLog.w(TAG, "NSD discovery failed to start: $errorCode (UDP discovery continues)")
                main.post { listener = null; releaseLock() }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                FcLog.w(TAG, "Discovery failed to stop: $errorCode")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post { enqueueResolve(info) }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                // Not removed immediately: mDNS "lost" events are noisy, and UDP keeps the list fresh.
                FcLog.d(TAG, "NSD lost ${info.serviceName}")
            }
        }
        listener = l
        try {
            nsd.discoverServices(Protocol.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            FcLog.w(TAG, "discoverServices threw", e)
            listener = null
            releaseLock()
        }
    }

    fun stop() {
        stopUdp()
        listener?.let { l ->
            try { nsd.stopServiceDiscovery(l) } catch (ignored: Exception) {}
        }
        listener = null
        resolveQueue.clear()
        resolving = false
        searching.value = false
        releaseLock()
    }

    // Clears the list and searches again (the "refresh" button)
    fun restart() {
        stop()
        found.value = emptyList()
        main.postDelayed({ start() }, 300)
    }

    // ---- UDP broadcast discovery ------------------------------------------------------------

    private fun startUdp() {
        if (udpRunning) return
        udpRunning = true
        searching.value = true
        udpThread = Thread({ udpLoop() }, "FitCast-UdpDiscovery").apply { isDaemon = true; start() }
    }

    private fun stopUdp() {
        udpRunning = false
        udpSocket?.close()
        udpSocket = null
        udpThread = null
    }

    private fun udpLoop() {
        val socket = try {
            DatagramSocket().apply {
                broadcast = true
                soTimeout = 500
            }
        } catch (e: Exception) {
            FcLog.w(TAG, "UDP discovery unavailable", e)
            return
        }
        udpSocket = socket
        val request = Discovery.encodeRequest()
        val buf = ByteArray(1024)
        var lastSend = 0L
        try {
            while (udpRunning) {
                val now = System.nanoTime() / 1_000_000
                if (now - lastSend >= 2_000) {
                    lastSend = now
                    for (target in broadcastAddresses()) {
                        try {
                            socket.send(DatagramPacket(request, request.size, target, Discovery.PORT))
                        } catch (e: Exception) {
                            FcLog.d(TAG, "Broadcast to ${target.hostAddress} failed: ${e.message}")
                        }
                    }
                }
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val r = Discovery.decodeResponse(packet.data, packet.length) ?: continue
                val host = packet.address?.hostAddress ?: continue
                val endpoint = ReceiverEndpoint(name = r.name, host = host, port = r.port, id = r.id, protocolVersion = r.version)
                main.post { addEndpoint(endpoint, "UDP") }
            }
        } catch (e: Exception) {
            if (udpRunning) FcLog.w(TAG, "UDP discovery stopped", e)
        } finally {
            socket.close()
        }
    }

    // 255.255.255.255 plus each Wi-Fi/Ethernet subnet's directed broadcast (some routers only pass those)
    private fun broadcastAddresses(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNullTo(list) { it.broadcast }
        } catch (e: Exception) {
            FcLog.d(TAG, "Could not list interfaces: ${e.message}")
        }
        list += InetAddress.getByName("255.255.255.255")
        return list.distinct()
    }

    // Adds or updates a receiver, de-duplicating by id, then by address
    private fun addEndpoint(endpoint: ReceiverEndpoint, via: String) {
        val existing = found.value
        val same = existing.firstOrNull {
            (endpoint.id.isNotEmpty() && it.id == endpoint.id) || (it.host == endpoint.host && it.port == endpoint.port)
        }
        if (same == endpoint) return
        if (same == null) FcLog.i(TAG, "Found ${endpoint.name} at ${endpoint.host}:${endpoint.port} via $via")
        found.value = existing.filterNot { it === same } + endpoint
    }

    private fun releaseLock() {
        try { multicastLock?.release() } catch (ignored: Exception) {}
        multicastLock = null
    }

    private fun enqueueResolve(info: NsdServiceInfo) {
        resolveQueue.addLast(info)
        resolveNext()
    }

    @Suppress("DEPRECATION") // resolveService is deprecated on API 34 but still works and is simple
    private fun resolveNext() {
        if (resolving) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        try {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    FcLog.w(TAG, "Resolve failed for ${info.serviceName}: $errorCode")
                    main.post { resolving = false; resolveNext() }
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        addResolved(info)
                        resolveNext()
                    }
                }
            })
        } catch (e: Exception) {
            FcLog.w(TAG, "resolveService threw", e)
            resolving = false
        }
    }

    @Suppress("DEPRECATION")
    private fun addResolved(info: NsdServiceInfo) {
        val address: InetAddress? = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses.firstOrNull { it is Inet4Address } ?: info.hostAddresses.firstOrNull()
        } else {
            info.host
        }
        val host = address?.hostAddress ?: return
        val attrs = info.attributes
        fun attr(key: String) = attrs[key]?.let { String(it, Charsets.UTF_8) }
        val endpoint = ReceiverEndpoint(
            name = attr(Protocol.TxtKeys.NAME) ?: info.serviceName,
            host = host,
            port = info.port,
            id = attr(Protocol.TxtKeys.ID) ?: "",
            protocolVersion = attr(Protocol.TxtKeys.VERSION)?.toIntOrNull() ?: Protocol.VERSION,
        )
        addEndpoint(endpoint, "NSD")
    }

    companion object {
        private const val TAG = "Discovery"
    }
}
