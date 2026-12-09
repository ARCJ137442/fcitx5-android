/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One device seen on the LAN.
 *
 * Nothing here is trusted: [groupIdHandle] is sha256(groupId) truncated, so two
 * devices can tell they belong to the same group without either of them
 * announcing the group id or the key. The sync itself still authenticates with
 * the group key.
 */
data class DiscoveredPeer(
    val serviceName: String,
    val deviceId: String,
    val deviceName: String,
    val host: String?,
    val port: Int,
    val groupIdHandle: String?,
    val lastSeen: Long,
)

/**
 * DNS-SD (`_rimelansync._tcp.`) service registration and browsing.
 *
 * Android's NsdManager is callback-based and needs every listener resolve to be
 * matched with a stop call, which is the bulk of the code here. Resolution is
 * deliberately serialized: the platform resolves one service at a time, and
 * parallel resolves produce `FAILURE_ALREADY_ACTIVE`.
 */
class NsdDiscovery(context: Context) {

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val peers = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    private val resolving = ConcurrentHashMap<String, Long>()
    private val nextResolveToken = AtomicLong()

    val discovered: StateFlow<Map<String, DiscoveredPeer>> = peers.asStateFlow()

    /** Drops everything resolved so far; used when the group or the port changes. */
    fun clear() {
        resolving.clear()
        peers.value = emptyMap()
    }

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    /** @return false when the platform has no NSD service or registration failed. */
    fun register(deviceId: String, deviceName: String, port: Int, groupIdHandle: String?): Boolean {
        val manager = nsd ?: return false
        unregister()
        val info = NsdServiceInfo().apply {
            serviceName = serviceNameFor(deviceId)
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("v", "1")
            setAttribute("did", deviceId)
            setAttribute("name", deviceName)
            groupIdHandle?.let { setAttribute("sid", it) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Timber.d("rime-sync: advertising ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Timber.w("rime-sync: registration failed ($errorCode)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        return try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            registrationListener = listener
            true
        } catch (e: Exception) {
            Timber.w(e, "rime-sync: cannot advertise")
            false
        }
    }

    fun unregister() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsd?.unregisterService(listener) }
    }

    fun startBrowsing() {
        val manager = nsd ?: return
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Timber.d("rime-sync: discovery started")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceType != SERVICE_TYPE) return
                resolve(manager, info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                resolving.remove(info.serviceName)
                peers.value = peers.value - info.serviceName
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                discoveryListener = null
                Timber.w("rime-sync: discovery failed ($errorCode)")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            discoveryListener = listener
        } catch (e: Exception) {
            Timber.w(e, "rime-sync: cannot browse")
        }
    }

    fun stopBrowsing() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        resolving.clear()
        runCatching { nsd?.stopServiceDiscovery(listener) }
    }

    /**
     * Resolves one service, one at a time.
     *
     * A service that is already being resolved, or already known for this
     * round, is skipped rather than queued: the map keyed by service name is
     * the actual state, and a second resolve would only overwrite it.
     */
    private fun resolve(manager: NsdManager, info: NsdServiceInfo) {
        val serviceName = info.serviceName
        val token = nextResolveToken.incrementAndGet()
        if (resolving.putIfAbsent(serviceName, token) != null) return
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                resolving.remove(serviceName, token)
            }

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                // Ignore callbacks invalidated by clear(), service loss, or a
                // later resolve of the same service name.
                if (!resolving.remove(serviceName, token)) return
                val attributes = readAttributes(resolved)
                val deviceId = attributes["did"]
                if (deviceId == null) {
                    Timber.w("rime-sync: " + resolved.serviceName + " has no did")
                    return
                }
                peers.value = peers.value + (
                    resolved.serviceName to DiscoveredPeer(
                        serviceName = resolved.serviceName,
                        deviceId = deviceId,
                        deviceName = attributes["name"] ?: deviceId.take(6),
                        host = resolved.host?.hostAddress,
                        port = resolved.port,
                        groupIdHandle = attributes["sid"],
                        lastSeen = System.currentTimeMillis(),
                    )
                )
            }
        }
        try {
            manager.resolveService(info, listener)
        } catch (e: Exception) {
            resolving.remove(serviceName, token)
            Timber.w(e, "rime-sync: cannot resolve " + serviceName)
        }
    }

    /** TXT attributes as UTF-8 text; a malformed record is skipped, not fatal. */
    private fun readAttributes(info: NsdServiceInfo): Map<String, String> {
        val out = HashMap<String, String>()
        runCatching { info.attributes }.getOrNull()?.forEach { (key, value) ->
            if (key != null && value != null) out[key] = String(value, Charsets.UTF_8)
        }
        return out
    }

    companion object {
        const val SERVICE_TYPE = "_rimelansync._tcp."

        fun serviceNameFor(deviceId: String): String =
            "RimeSync-${deviceId.take(24).replace('.', '-')}"
    }
}
