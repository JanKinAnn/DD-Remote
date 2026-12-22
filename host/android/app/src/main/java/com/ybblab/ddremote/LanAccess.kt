// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ext.SdkExtensions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.UUID

/** The owner's permission belongs to one Wi-Fi network and is kept only for the current process. */
internal class LanAccess(private val context: Context) {
    data class State(
        val enabled: Boolean = false,
        val address: String? = null,
        val port: Int? = null,
        val listenerReady: Boolean = false,
        val generation: Long = 0L,
    )

    internal data class Fingerprint(
        val subnet: String,
        val gateway: String?,
        val dhcpServer: String?,
        val dnsServers: Set<String> = emptySet(),
        val domains: String? = null,
    ) {
        /** True when two Wi-Fi link snapshots belong to the same local network. */
        fun sameNetwork(other: Fingerprint): Boolean {
            if (subnet != other.subnet) return false
            if (gateway != null && other.gateway != null && gateway != other.gateway) return false
            if (dhcpServer != null && other.dhcpServer != null && dhcpServer != other.dhcpServer) return false
            if (dnsServers.isNotEmpty() && other.dnsServers.isNotEmpty() && dnsServers != other.dnsServers) return false
            val d1 = domains?.trim()?.takeIf { it.isNotEmpty() }
            val d2 = other.domains?.trim()?.takeIf { it.isNotEmpty() }
            if (d1 != null && d2 != null && !d1.equals(d2, ignoreCase = true)) return false
            return gateway != null || dhcpServer != null || (other.gateway == null && other.dhcpServer == null)
        }
    }

    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private var chosen: Network? = null
    private var approvedNetwork: Fingerprint? = null
    private var blocked = false
    private var wanted = false
    private var server: RemoteHttpServer? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var binding: Pair<Inet4Address, IpPrefix>? = null
    private var listenerGeneration = 0L
    private val expirePending = Runnable { setEnabled(false) }

    init {
        val wifiRequest = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (chosen == null && approvedNetwork != null) {
                    manager.getLinkProperties(network)?.let { tryReattach(network, it) }
                } else if (chosen == null && wanted) {
                    setEnabled(true)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (network == chosen) {
                    fingerprint(properties)?.let { approvedNetwork = it }
                    update(properties)
                } else if (chosen == null && approvedNetwork != null) {
                    tryReattach(network, properties)
                }
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (network != chosen) return
                val wasBlocked = this@LanAccess.blocked
                this@LanAccess.blocked = blocked
                if (wasBlocked && !blocked) {
                    update(manager.getLinkProperties(network), force = true)
                }
            }

            override fun onLost(network: Network) {
                if (network != chosen) return
                chosen = null
                blocked = false
                closeEndpoint()
                if (approvedNetwork != null) {
                    // Brief Wi-Fi sleep or AP roaming on a locked phone replaces the Network handle;
                    // keep permission for a short grace window so the same Wi-Fi reattaches automatically.
                    _state.value = State(enabled = true, address = null, port = null, listenerReady = false, generation = listenerGeneration)
                    handler.removeCallbacks(expirePending)
                    handler.postDelayed(expirePending, WIFI_REATTACH_GRACE_MS)
                } else {
                    setEnabled(false)
                }
            }
        }
        manager.registerNetworkCallback(wifiRequest, callback, handler)
        val vpnRequest = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { manager.registerNetworkCallback(vpnRequest, callback, handler) }
    }

    private fun tryReattach(network: Network, properties: LinkProperties) {
        val expected = approvedNetwork ?: return
        val candidate = fingerprint(properties) ?: return
        if (!expected.sameNetwork(candidate)) {
            setEnabled(false)
            return
        }
        handler.removeCallbacks(expirePending)
        chosen = network
        blocked = false
        approvedNetwork = candidate
        update(properties)
    }

    @Suppress("DEPRECATION") // Include connected Wi-Fi when another transport is the system default.
    fun setEnabled(enabled: Boolean) {
        if (!enabled) {
            wanted = false
            handler.removeCallbacks(expirePending)
            approvedNetwork = null
            chosen = null
            blocked = false
            closeEndpoint()
            _state.value = State()
            return
        }
        wanted = true
        if (chosen != null) return
        val wifiCandidates = manager.allNetworks.filter { network ->
            manager.getNetworkCapabilities(network)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } == true && address(manager.getLinkProperties(network)) != null
        }
        val fallbackCandidates = if (wifiCandidates.isNotEmpty()) emptyList() else {
            manager.allNetworks.filter { network ->
                manager.getNetworkCapabilities(network)?.let {
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                } == true && address(manager.getLinkProperties(network)) != null
            }
        }
        val candidates = wifiCandidates.ifEmpty { fallbackCandidates }
        val selected = manager.activeNetwork?.takeIf { it in candidates } ?: candidates.firstOrNull() ?: return
        val properties = manager.getLinkProperties(selected)
        handler.removeCallbacks(expirePending)
        chosen = selected
        blocked = false
        approvedNetwork = fingerprint(properties)
        update(properties)
    }

    fun attach(next: RemoteHttpServer) {
        if (!next.isRunning()) return
        server?.let { if (it !== next) closeEndpoint() }
        server = next
        update(chosen?.let { manager.getLinkProperties(it) })
    }

    fun detach(previous: RemoteHttpServer) {
        if (server !== previous) return
        closeEndpoint()
        server = null
        _state.value = State(enabled = chosen != null || approvedNetwork != null)
    }

    private fun update(properties: LinkProperties?, force: Boolean = false) {
        val next = address(properties)
        if (!force && binding != null && binding == next && (server?.lanPort ?: 0) > 0) return
        closeEndpoint()
        val network = chosen
        val current = server
        if (network != null && current != null && next != null &&
            current.openLan(next.first, next.second)) {
            binding = next
            val boundPort = current.lanPort
            val boundGeneration = ++listenerGeneration
            val generationForNsd = boundGeneration
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(service: NsdServiceInfo) {
                    if (generationForNsd != listenerGeneration) return
                    val active = binding
                    if (active != null && server?.lanPort == boundPort) {
                        _state.value = State(
                            enabled = true,
                            address = active.first.hostAddress,
                            port = boundPort,
                            listenerReady = true,
                            generation = boundGeneration,
                        )
                    }
                }
                override fun onRegistrationFailed(service: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(service: NsdServiceInfo) {}
                override fun onUnregistrationFailed(service: NsdServiceInfo, errorCode: Int) {}
            }
            // Registering on one network needs Android 14, or Android 13 with SDK extension 3.
            val scoped = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 3
            val service = NsdServiceInfo().apply {
                serviceName = "DD-Remote " + UUID.randomUUID().toString().take(6)
                serviceType = "_ddremote._tcp."
                if (scoped) setNetwork(network)
                port = boundPort
            }
            val registered = runCatching {
                if (scoped) nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, context.mainExecutor, listener)
                else nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
            }.isSuccess
            if (registered) {
                registration = listener
            }
            _state.value = State(
                enabled = true,
                address = binding?.first?.hostAddress,
                port = boundPort,
                listenerReady = true,
                generation = boundGeneration,
            )
        } else {
            _state.value = State(
                enabled = network != null || approvedNetwork != null,
                address = binding?.first?.hostAddress,
                port = binding?.let { current?.lanPort },
                listenerReady = binding != null,
                generation = listenerGeneration,
            )
        }
    }

    private fun closeEndpoint() {
        listenerGeneration++
        server?.closeLan()
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        binding = null
    }

    private fun fingerprint(properties: LinkProperties?): Fingerprint? {
        val (_, prefix) = address(properties) ?: return null
        val gateway = properties?.routes?.firstOrNull { route ->
            route.isDefaultRoute && route.gateway is Inet4Address
        }?.gateway?.hostAddress
        val dhcp = properties?.dhcpServerAddress?.hostAddress
        val dns = properties?.dnsServers?.mapNotNull { it.hostAddress?.substringBefore('%') }?.toSet().orEmpty()
        val domains = properties?.domains?.trim()?.takeIf { it.isNotEmpty() }
        return Fingerprint(prefix.toString(), gateway, dhcp, dns, domains)
    }

    private fun address(properties: LinkProperties?): Pair<Inet4Address, IpPrefix>? {
        val link = properties?.linkAddresses?.firstOrNull {
            val ip = it.address
            ip is Inet4Address && isPrivateLanAddress(ip) && it.prefixLength in 1..32
        } ?: return null
        return (link.address as Inet4Address) to IpPrefix(link.address, link.prefixLength)
    }

    internal companion object {
        const val WIFI_REATTACH_GRACE_MS = 30_000L

        /** RFC1918 private IPv4 addresses used on local Wi-Fi, routed VLANs, and virtual LANs. */
        fun isPrivateLanAddress(ip: Inet4Address): Boolean =
            ip.isSiteLocalAddress && !ip.isLoopbackAddress
    }
}
