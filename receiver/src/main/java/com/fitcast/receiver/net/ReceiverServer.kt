package com.fitcast.receiver.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.fitcast.protocol.Discovery
import com.fitcast.protocol.Handshake
import com.fitcast.protocol.HelloAck
import com.fitcast.protocol.PacketReader
import com.fitcast.protocol.PacketWriter
import com.fitcast.protocol.Protocol
import com.fitcast.receiver.ReceiverIdentity
import com.fitcast.receiver.util.RxLog
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

// TCP server + NSD advertisement
class ReceiverServer(
    context: Context,
    private val identity: ReceiverIdentity,
    private val sessionFactory: (Socket) -> ReceiverSession,
) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var multicastLock: WifiManager.MulticastLock? = null
    private var udpSocket: DatagramSocket? = null
    private var udpThread: Thread? = null
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var running = false
    @Volatile var current: ReceiverSession? = null
        private set

    // Port actually bound (the default unless it was taken)
    var port: Int = 0
        private set

    fun start() {
        if (running) return
        running = true
        val ss = ServerSocket()
        ss.reuseAddress = true
        try {
            ss.bind(InetSocketAddress(Protocol.DEFAULT_PORT))
        } catch (e: IOException) {
            RxLog.w(TAG, "Port ${Protocol.DEFAULT_PORT} busy, using a random port", e)
            ss.bind(InetSocketAddress(0))
        }
        serverSocket = ss
        port = ss.localPort
        acceptThread = Thread({ acceptLoop(ss) }, "FitCastRx-Accept").apply { start() }
        // Some Wi-Fi drivers filter broadcast/multicast packets unless a lock is held.
        multicastLock = wifi?.createMulticastLock("FitCastRx")?.apply {
            setReferenceCounted(false)
            try { acquire() } catch (e: SecurityException) { RxLog.w(TAG, "No multicast lock", e) }
        }
        startUdpResponder()
        register()
        RxLog.i(TAG, "Listening on port $port")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (e: IOException) {
                if (running) RxLog.w(TAG, "accept failed", e)
                break
            }
            if (current != null) {
                Thread({ rejectBusy(socket) }, "FitCastRx-Busy").start()
                continue
            }
            val session = sessionFactory(socket)
            current = session
            Thread({
                try {
                    session.run()
                } finally {
                    if (current === session) current = null
                }
            }, "FitCastRx-Session").start()
        }
    }

    private fun rejectBusy(socket: Socket) {
        try {
            socket.soTimeout = 5_000
            val reader = PacketReader(socket.getInputStream())
            val writer = PacketWriter(socket.getOutputStream())
            Handshake.readSenderHello(reader, writer)
            writer.write(HelloAck(HelloAck.Status.BUSY, message = "${identity.name} is already showing another phone."))
        } catch (ignored: Exception) {
        } finally {
            try { socket.close() } catch (ignored: IOException) {}
        }
    }

    // Answers phones' UDP broadcast discovery requests (works where mDNS is blocked)
    private fun startUdpResponder() {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(Discovery.PORT))
            }
        } catch (e: Exception) {
            RxLog.w(TAG, "UDP discovery port ${Discovery.PORT} unavailable (NSD and manual IP still work)", e)
            return
        }
        udpSocket = socket
        udpThread = Thread({
            val buf = ByteArray(256)
            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: IOException) {
                    break
                }
                if (!Discovery.isRequest(packet.data, packet.length)) continue
                val reply = Discovery.encodeResponse(identity.name, port, identity.id)
                try {
                    socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    RxLog.i(TAG, "Answered discovery from ${packet.address.hostAddress}")
                } catch (e: IOException) {
                    RxLog.w(TAG, "Discovery reply failed", e)
                }
            }
        }, "FitCastRx-UdpDiscovery").apply { isDaemon = true; start() }
    }

    private fun register() {
        val info = NsdServiceInfo().apply {
            serviceName = identity.name
            serviceType = Protocol.NSD_SERVICE_TYPE
            port = this@ReceiverServer.port
            setAttribute(Protocol.TxtKeys.VERSION, Protocol.VERSION.toString())
            setAttribute(Protocol.TxtKeys.NAME, identity.name)
            setAttribute(Protocol.TxtKeys.ID, identity.id)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                RxLog.i(TAG, "NSD registered as ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                RxLog.w(TAG, "NSD registration failed: $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registration = l
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            RxLog.w(TAG, "NSD registerService threw (manual IP entry still works)", e)
            registration = null
        }
    }

    fun stop(reason: String = "The TV app was closed.") {
        running = false
        registration?.let { try { nsd.unregisterService(it) } catch (ignored: Exception) {} }
        registration = null
        current?.stop(reason)
        current = null
        try { serverSocket?.close() } catch (ignored: IOException) {}
        serverSocket = null
        acceptThread = null
        udpSocket?.close()
        udpSocket = null
        udpThread = null
        try { multicastLock?.release() } catch (ignored: Exception) {}
        multicastLock = null
    }

    companion object {
        private const val TAG = "Server"

        // This TV's IPv4 addresses for the idle screen (Wi-Fi and Ethernet), best first
        fun localIpv4Addresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy { ni ->
                    when {
                        ni.name.startsWith("wlan") -> 0
                        ni.name.startsWith("eth") -> 1
                        else -> 2
                    }
                }
                .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>() }
                .mapNotNull { it.hostAddress }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
