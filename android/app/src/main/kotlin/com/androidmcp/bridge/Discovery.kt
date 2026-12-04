package com.androidmcp.bridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.Collections

/** 通过 mDNS 与 UDP 广播宣告桥；token 永不参与广播。 */
class Discovery(context: Context, private val port: Int) {
    private val context: Context = context.applicationContext
    private var manager: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null
    private var beaconThread: Thread? = null

    @Volatile
    private var running = false
    private var retried = false

    fun start() {
        running = true
        register()
        beaconThread = Thread({ beaconLoop() }, "bridge-beacon").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        beaconThread?.interrupt()
        val nsd = manager
        val registration = listener
        if (nsd != null && registration != null) {
            try {
                nsd.unregisterService(registration)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun register() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        manager = nsd
        val info = NsdServiceInfo().apply {
            serviceName = "android-mcp-" + Prefs.id(context)
            serviceType = SERVICE_TYPE
            // 必须写 this@Discovery.port：apply 的接收者是 NsdServiceInfo，裸写 port 会解析成
            // 它自己的 port 属性（默认 0），registerService 随即抛 IllegalArgumentException("Invalid port number")。
            setPort(this@Discovery.port)
        }
        try {
            val service = BridgeAccessibilityService.get()
            info.setAttribute("id", Prefs.id(context))
            info.setAttribute("alias", Prefs.alias(context))
            info.setAttribute("a11y", if (service != null) "1" else "0")
            info.setAttribute("take_ss", if (service?.canTakeScreenshot() == true) "1" else "0")
            info.setAttribute("v", "11")
        } catch (ignored: Exception) {
        }

        listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(registered: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered as " + registered.serviceName)
            }

            override fun onRegistrationFailed(failed: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
                if (retried) return
                retried = true
                val retry = NsdServiceInfo().apply {
                    serviceName = "android-mcp-" + Prefs.id(context) + "-" + (System.currentTimeMillis() % 1000)
                    serviceType = SERVICE_TYPE
                    setPort(this@Discovery.port)
                }
                try {
                    retry.setAttribute("id", Prefs.id(context))
                    retry.setAttribute("alias", Prefs.alias(context))
                    retry.setAttribute("v", "1")
                } catch (ignored: Exception) {
                }
                try {
                    nsd.registerService(retry, NsdManager.PROTOCOL_DNS_SD, this)
                } catch (ignored: Exception) {
                }
            }

            override fun onServiceUnregistered(unregistered: NsdServiceInfo) {
                Log.i(TAG, "mDNS unregistered")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }

        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: Exception) {
            Log.w(TAG, "cannot register mDNS", error)
        }
    }

    private fun beaconLoop() {
        while (running) {
            var socket: DatagramSocket? = null
            try {
                val host = localAddress()
                val payload = JSONObject()
                    .put("svc", "android-mcp")
                    .put("id", Prefs.id(context))
                    .put("alias", Prefs.alias(context))
                    .put("port", port)
                if (host != null) payload.put("host", host)
                val data = payload.toString().toByteArray(StandardCharsets.UTF_8)
                socket = DatagramSocket().apply { broadcast = true }
                socket.send(
                    DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), UDP_PORT),
                )
                subnetBroadcast(host)?.let {
                    socket.send(DatagramPacket(data, data.size, InetAddress.getByName(it), UDP_PORT))
                }
            } catch (ignored: Exception) {
            } finally {
                try {
                    socket?.close()
                } catch (ignored: Exception) {
                }
            }
            try {
                Thread.sleep(3000L)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    companion object {
        private const val TAG = "AndroidMcpBridge"
        private const val SERVICE_TYPE = "_android-mcp._tcp"
        const val UDP_PORT = 45678

        private fun subnetBroadcast(host: String?): String? {
            if (host == null) return null
            val lastDot = host.lastIndexOf('.')
            return if (lastDot > 0) host.substring(0, lastDot) + ".255" else null
        }

        @JvmStatic
        fun localAddress(): String? = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .firstOrNull { (it.isLoopbackAddress || it.isSiteLocalAddress) && it.address.size == 4 }
                ?.hostAddress
        } catch (ignored: Exception) {
            null
        }
    }
}
