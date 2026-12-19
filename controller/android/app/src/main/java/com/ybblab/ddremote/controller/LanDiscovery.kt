// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.controller

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

/** Browse through Android's network service discovery, including on Wi-Fi with multicast filtering. */
@Suppress("DEPRECATION") // resolveService supports Android 8 and is serialized below.
internal class LanDiscovery(context: Context, private val report: (String, Int) -> Unit) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val devices = mutableMapOf<String, Pair<String, Int>>()
    private val found = mutableMapOf<String, NsdServiceInfo>()
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var running = false
    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, code: Int) = handler.post { stop() }.let { Unit }
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
        override fun onServiceFound(service: NsdServiceInfo) {
            handler.post {
                if (running && found.size < 48 && service.serviceName !in found) {
                    found[service.serviceName] = service
                    waiting.addLast(service)
                    resolveNext()
                }
            }
        }
        override fun onServiceLost(service: NsdServiceInfo) {
            handler.post {
                found.remove(service.serviceName)
                devices.remove(service.serviceName)
                waiting.removeAll { it.serviceName == service.serviceName }
            }
        }
    }

    fun browse() {
        devices.values.forEach { (ip, port) -> report(ip, port) }
        if (running) return
        running = runCatching {
            manager.discoverServices("_ddremote._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        }.isSuccess
    }

    fun stop() {
        if (running) runCatching { manager.stopServiceDiscovery(listener) }
        running = false
        waiting.clear()
        found.clear()
        devices.clear()
    }

    private fun resolveNext() {
        if (resolving || !running) return
        val service = waiting.removeFirstOrNull() ?: return
        resolving = true
        val resolver = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                handler.post { complete(service, null) }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                handler.post { complete(service, info) }
            }
        }
        if (runCatching { manager.resolveService(service, resolver) }.isFailure) complete(service, null)
    }

    private fun complete(service: NsdServiceInfo, info: NsdServiceInfo?) {
        resolving = false
        if (running && found[service.serviceName] === service) {
            val port = info?.port?.takeIf { it in 1..65535 }
            if (info != null && port != null) {
                val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                val ip = addresses.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }?.hostAddress
                if (ip != null) {
                    devices[service.serviceName] = ip to port
                    report(ip, port)
                }
            }
            if (service.serviceName !in devices) found.remove(service.serviceName)
        }
        resolveNext()
    }
}
