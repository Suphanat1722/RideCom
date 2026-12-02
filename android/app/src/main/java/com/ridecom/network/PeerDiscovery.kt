package com.ridecom.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.ridecom.protocol.RideComProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredPeer(
    val name: String,
    val host: String,
    val port: Int
)

class PeerDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null

    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var registeredName: String? = null

    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    fun start(deviceName: String, port: Int = RideComProtocol.DEFAULT_PORT) {
        stop()
        acquireMulticastLock()
        registerService(deviceName, port)
        startDiscovery()
    }

    private fun acquireMulticastLock() {
        try {
            val lock = wifiManager.createMulticastLock("RideCom::mDNSLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (_: Throwable) {}
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Throwable) {}
        multicastLock = null
    }

    private fun registerService(deviceName: String, port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = deviceName
            serviceType = RideComProtocol.SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                registeredName = serviceInfo.serviceName
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        regListener = listener
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {}
    }

    private fun startDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName == registeredName) return
                enqueueResolve(serviceInfo)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                _peers.update { list -> list.filterNot { it.name == serviceInfo.serviceName } }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discListener = listener
        try {
            nsdManager.discoverServices(
                RideComProtocol.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        } catch (_: Throwable) {}
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        resolveQueue.offer(serviceInfo)
        drainResolveQueue()
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue() {
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        try {
            nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    resolving.set(false)
                    drainResolveQueue()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val hostAddr = info.host?.hostAddress
                    val localIp = getLocalWifiIp()
                    if (!hostAddr.isNullOrBlank() && hostAddr != localIp && info.serviceName != registeredName) {
                        val peer = DiscoveredPeer(info.serviceName, hostAddr, info.port)
                        _peers.update { current ->
                            current.filterNot { it.host == hostAddr || it.name == info.serviceName } + peer
                        }
                    }
                    resolving.set(false)
                    drainResolveQueue()
                }
            })
        } catch (_: Throwable) {
            resolving.set(false)
            drainResolveQueue()
        }
    }

    fun stop() {
        resolveQueue.clear()
        resolving.set(false)
        regListener?.let {
            try { nsdManager.unregisterService(it) } catch (_: Throwable) {}
        }
        discListener?.let {
            try { nsdManager.stopServiceDiscovery(it) } catch (_: Throwable) {}
        }
        regListener = null
        discListener = null
        releaseMulticastLock()
        _peers.value = emptyList()
    }

    companion object {
        fun getLocalWifiIp(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                var apIp: String? = null
                var wlanIp: String? = null
                var fallback: String? = null
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase()
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (name.startsWith("ap") || name.startsWith("swlan")) {
                                if (apIp == null) apIp = ip
                            } else if (name.startsWith("wlan")) {
                                if (wlanIp == null) wlanIp = ip
                            } else if (fallback == null) {
                                fallback = ip
                            }
                        }
                    }
                }
                apIp ?: wlanIp ?: fallback
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Reads the real OS IPv4 default gateway from active Wi-Fi LinkProperties (handles Android 11+
         * randomized Hotspot host IPs such as 192.168.187.142 that no longer end in .1), falling back
         * to x.x.x.1 only when OS routing metadata is unavailable.
         */
        fun getDefaultGatewayIp(context: Context, localIp: String? = getLocalWifiIp()): String? {
            try {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    val activeNet = cm.activeNetwork
                    val nets = buildList {
                        if (activeNet != null) add(activeNet)
                        @Suppress("DEPRECATION")
                        cm.allNetworks.forEach { if (it != activeNet) add(it) }
                    }
                    for (net in nets) {
                        val caps = cm.getNetworkCapabilities(net) ?: continue
                        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                        val lp = cm.getLinkProperties(net) ?: continue
                        val defaultRouteGw = lp.routes
                            .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                            ?.gateway?.hostAddress
                        if (!defaultRouteGw.isNullOrBlank() && defaultRouteGw != "0.0.0.0" && defaultRouteGw != localIp) {
                            return defaultRouteGw
                        }
                        val anyGw = lp.routes
                            .firstOrNull { it.gateway is Inet4Address && it.gateway?.isAnyLocalAddress == false }
                            ?.gateway?.hostAddress
                        if (!anyGw.isNullOrBlank() && anyGw != "0.0.0.0" && anyGw != localIp) {
                            return anyGw
                        }
                    }
                }
            } catch (_: Throwable) {}
            return guessHotspotGateway(localIp)
        }

        fun guessHotspotGateway(localIp: String?): String? {
            if (localIp == null) return null
            val parts = localIp.split(".")
            if (parts.size != 4) return null
            val gw = "${parts[0]}.${parts[1]}.${parts[2]}.1"
            return if (gw == localIp) null else gw
        }

        fun defaultDeviceName(): String = Build.MODEL.ifBlank { "Android Rider" }
    }
}
