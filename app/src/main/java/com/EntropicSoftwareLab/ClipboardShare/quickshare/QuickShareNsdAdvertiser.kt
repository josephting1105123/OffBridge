package com.EntropicSoftwareLab.ClipboardShare.quickshare

import android.content.Context
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.EntropicSoftwareLab.ClipboardShare.FILE_BRIDGE_PREFS
import com.EntropicSoftwareLab.ClipboardShare.Ports
import com.EntropicSoftwareLab.ClipboardShare.SecurityVault
import com.EntropicSoftwareLab.ClipboardShare.TransferDaemon
import com.EntropicSoftwareLab.ClipboardShare.transport.TransportDiag

/**
 * Publishes the Quick Share mDNS service (`_FC9F5ED42C8A._tcp`) via Android's [NsdManager] while
 * [SecurityVault.isDiscoverable] is true, and unregisters immediately when discoverability is
 * turned off or [stop] is called.
 */
class QuickShareNsdAdvertiser(
    context: Context,
    private val port: Int = Ports.QUICK_SHARE,
    private val onDiscoverableChanged: (Boolean) -> Unit = {},
) {
    private val appContext: Context = context.applicationContext
    private val nsdManager: NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    @Volatile private var running = false
    private var activeListener: NsdManager.RegistrationListener? = null
    private var advertisedName: String? = null

    // Held in strong fields: SharedPreferences stores listeners in a WeakHashMap.
    private val discoverablePrefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_IS_DISCOVERABLE) {
                val discoverable = SecurityVault.isDiscoverable(appContext)
                syncRegistration()
                onDiscoverableChanged(discoverable)
            }
        }

    private val deviceNamePrefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_DEVICE_NAME) {
                refreshIfNameChanged()
            }
        }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        // Prime SecurityVault's one-time migration before attaching to OffBridge_Prefs.
        SecurityVault.isDiscoverable(appContext)
        plainPrefs().registerOnSharedPreferenceChangeListener(discoverablePrefListener)
        appPrefs().registerOnSharedPreferenceChangeListener(deviceNamePrefListener)
        syncRegistration()
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        runCatching { plainPrefs().unregisterOnSharedPreferenceChangeListener(discoverablePrefListener) }
        runCatching { appPrefs().unregisterOnSharedPreferenceChangeListener(deviceNamePrefListener) }
        unregisterLocked()
    }

    @Synchronized
    private fun syncRegistration() {
        val shouldAdvertise = running && SecurityVault.isDiscoverable(appContext)
        if (shouldAdvertise) {
            if (activeListener == null) registerLocked()
        } else {
            unregisterLocked()
        }
    }

    @Synchronized
    private fun refreshIfNameChanged() {
        if (!running || !SecurityVault.isDiscoverable(appContext)) return
        val name = currentDeviceName()
        if (activeListener != null && name == advertisedName) return
        unregisterLocked()
        registerLocked()
    }

    private fun registerLocked() {
        val manager = nsdManager ?: run {
            TransportDiag.log("QuickShare: NsdManager unavailable")
            return
        }
        val endpointId = QuickShareEndpoint.randomEndpointId()
        val name = currentDeviceName()
        val endpointInfo = QuickShareEndpoint.endpointInfo(
            deviceName = name,
            deviceType = QuickShareEndpoint.DEVICE_TYPE_PHONE,
        )
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = QuickShareEndpoint.instanceName(endpointId)
            serviceType = QuickShareEndpoint.SERVICE_TYPE
            port = this@QuickShareNsdAdvertiser.port
            setAttribute("n", QuickShareEndpoint.base64Url(endpointInfo))
        }
        // Fresh RegistrationListener per registerService call so NsdManager never rejects a
        // rapid toggle with "Listener already in use" while an earlier unregister is finishing.
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                TransportDiag.log("QuickShare: NSD registration failed ($errorCode)")
                synchronized(this@QuickShareNsdAdvertiser) {
                    if (activeListener === this) {
                        activeListener = null
                        advertisedName = null
                    }
                }
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                TransportDiag.log("QuickShare: NSD unregistration failed ($errorCode)")
            }

            override fun onServiceRegistered(registered: NsdServiceInfo) {
                TransportDiag.log("QuickShare: NSD registered as ${registered.serviceName} on port $port")
            }

            override fun onServiceUnregistered(unregistered: NsdServiceInfo) {
                TransportDiag.log("QuickShare: NSD unregistered")
            }
        }
        try {
            activeListener = listener
            advertisedName = name
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            activeListener = null
            advertisedName = null
            TransportDiag.log("QuickShare: NSD registerService threw: ${e.message}")
        }
    }

    private fun unregisterLocked() {
        val listener = activeListener ?: return
        activeListener = null
        advertisedName = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    private fun currentDeviceName(): String {
        val saved = appPrefs().getString(KEY_DEVICE_NAME, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else TransferDaemon.customDeviceName.ifBlank { FALLBACK_NAME }
    }

    private fun plainPrefs(): SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private fun appPrefs(): SharedPreferences =
        appContext.getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)

    private companion object {
        const val PLAIN_PREFS_NAME = "OffBridge_Prefs"
        const val KEY_IS_DISCOVERABLE = "is_discoverable"
        const val KEY_DEVICE_NAME = "device_name"
        const val FALLBACK_NAME = "Android Device"
    }
}
