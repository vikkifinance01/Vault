package com.example.activity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.example.data.db.ActivityLogEntry
import com.example.data.model.ActivityCategory
import com.example.data.repository.LoopVaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Monitors Wi-Fi and Mobile Data connectivity continuously and logs every real
 * ON -> OFF or OFF -> ON transition into Room (`activity_logs` with category `CONNECTIVITY`).
 *
 * Uses separate NetworkRequest callbacks and active Network sets per transport so
 * LTE/5G handovers or dual-SIM switches do not produce false disconnect/reconnect flaps,
 * and persists the last known state across process restarts.
 */
object ConnectivityStatusMonitor {
    private const val TAG = "ConnectivityMonitor"
    private const val PREFS_NAME = "loopvault_connectivity_prefs"
    private const val KEY_INITIALIZED = "initialized"
    private const val KEY_WIFI_ON = "last_wifi_on"
    private const val KEY_MOBILE_ON = "last_mobile_on"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile
    private var started = false
    private var appContext: Context? = null
    private var repository: LoopVaultRepository? = null
    private var connectivityManager: ConnectivityManager? = null

    private val activeWifiNetworks = mutableSetOf<Network>()
    private val activeMobileNetworks = mutableSetOf<Network>()

    data class TransitionCheckResult(
        val entries: List<ActivityLogEntry>,
        val nextWifiOn: Boolean,
        val nextMobileOn: Boolean
    )

    /**
     * Pure helper that computes transition log rows when Wi-Fi or Mobile Data flips
     * between ON and OFF. Exposed for deterministic unit testing.
     */
    fun evaluateTransitions(
        previousWifiOn: Boolean,
        previousMobileOn: Boolean,
        currentWifiOn: Boolean,
        currentMobileOn: Boolean,
        timestampMs: Long
    ): TransitionCheckResult {
        val entries = mutableListOf<ActivityLogEntry>()
        val dateKey = ActivityClassifier.dateKeyOf(timestampMs)
        val overallSummary = when {
            currentWifiOn && currentMobileOn -> "Wi-Fi & Mobile Data active"
            currentWifiOn -> "Wi-Fi active (Mobile Data off)"
            currentMobileOn -> "Mobile Data active (Wi-Fi off)"
            else -> "Offline (No Wi-Fi or Mobile Data)"
        }

        if (currentWifiOn != previousWifiOn) {
            val fromState = if (previousWifiOn) "ON" else "OFF"
            val toState = if (currentWifiOn) "ON" else "OFF"
            entries.add(
                ActivityLogEntry(
                    uniqueKey = "conn_wifi_${toState.lowercase()}_$timestampMs",
                    timestampMs = timestampMs,
                    dateKey = dateKey,
                    category = ActivityCategory.CONNECTIVITY.name,
                    source = "Wi-Fi",
                    direction = toState,
                    title = "Wi-Fi turned $toState",
                    detail = "$fromState → $toState · $overallSummary"
                )
            )
        }

        if (currentMobileOn != previousMobileOn) {
            val fromState = if (previousMobileOn) "ON" else "OFF"
            val toState = if (currentMobileOn) "ON" else "OFF"
            entries.add(
                ActivityLogEntry(
                    uniqueKey = "conn_mobile_${toState.lowercase()}_$timestampMs",
                    timestampMs = timestampMs,
                    dateKey = dateKey,
                    category = ActivityCategory.CONNECTIVITY.name,
                    source = "Mobile Data",
                    direction = toState,
                    title = "Mobile Data turned $toState",
                    detail = "$fromState → $toState · $overallSummary"
                )
            )
        }

        return TransitionCheckResult(
            entries = entries,
            nextWifiOn = currentWifiOn,
            nextMobileOn = currentMobileOn
        )
    }

    fun start(context: Context, repo: LoopVaultRepository) {
        synchronized(lock) {
            if (started) return
            val ctx = context.applicationContext
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            appContext = ctx
            repository = repo
            connectivityManager = cm
            started = true

            seedActiveNetworks(cm)
            recordStateLocked(
                wifiOn = activeWifiNetworks.isNotEmpty(),
                mobileOn = activeMobileNetworks.isNotEmpty(),
                timestampMs = System.currentTimeMillis()
            )

            registerTransportCallback(
                cm = cm,
                transport = NetworkCapabilities.TRANSPORT_WIFI,
                targetSet = activeWifiNetworks
            )
            registerTransportCallback(
                cm = cm,
                transport = NetworkCapabilities.TRANSPORT_CELLULAR,
                targetSet = activeMobileNetworks
            )
        }
    }

    private fun seedActiveNetworks(cm: ConnectivityManager) {
        activeWifiNetworks.clear()
        activeMobileNetworks.clear()
        try {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    activeWifiNetworks.add(network)
                }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    activeMobileNetworks.add(network)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to inspect initial networks", e)
        }
    }

    private fun registerTransportCallback(
        cm: ConnectivityManager,
        transport: Int,
        targetSet: MutableSet<Network>
    ) {
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    val added = targetSet.add(network)
                    if (added) {
                        recordStateLocked(
                            wifiOn = activeWifiNetworks.isNotEmpty(),
                            mobileOn = activeMobileNetworks.isNotEmpty(),
                            timestampMs = System.currentTimeMillis()
                        )
                    }
                }
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    val removed = targetSet.remove(network)
                    if (removed) {
                        recordStateLocked(
                            wifiOn = activeWifiNetworks.isNotEmpty(),
                            mobileOn = activeMobileNetworks.isNotEmpty(),
                            timestampMs = System.currentTimeMillis()
                        )
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                synchronized(lock) {
                    val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasTransport(transport)
                    val changed = if (hasInternet) {
                        targetSet.add(network)
                    } else {
                        targetSet.remove(network)
                    }
                    if (changed) {
                        recordStateLocked(
                            wifiOn = activeWifiNetworks.isNotEmpty(),
                            mobileOn = activeMobileNetworks.isNotEmpty(),
                            timestampMs = System.currentTimeMillis()
                        )
                    }
                }
            }
        }

        try {
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback for transport=$transport", e)
        }
    }

    private fun recordStateLocked(
        wifiOn: Boolean,
        mobileOn: Boolean,
        timestampMs: Long
    ) {
        val ctx = appContext ?: return
        val repo = repository ?: return
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val initialized = prefs.getBoolean(KEY_INITIALIZED, false)

        if (!initialized) {
            prefs.edit()
                .putBoolean(KEY_INITIALIZED, true)
                .putBoolean(KEY_WIFI_ON, wifiOn)
                .putBoolean(KEY_MOBILE_ON, mobileOn)
                .apply()
            return
        }

        val prevWifi = prefs.getBoolean(KEY_WIFI_ON, wifiOn)
        val prevMobile = prefs.getBoolean(KEY_MOBILE_ON, mobileOn)
        val result = evaluateTransitions(
            previousWifiOn = prevWifi,
            previousMobileOn = prevMobile,
            currentWifiOn = wifiOn,
            currentMobileOn = mobileOn,
            timestampMs = timestampMs
        )

        if (result.entries.isNotEmpty()) {
            prefs.edit()
                .putBoolean(KEY_WIFI_ON, result.nextWifiOn)
                .putBoolean(KEY_MOBILE_ON, result.nextMobileOn)
                .apply()
            scope.launch {
                try {
                    repo.insertActivityLogs(result.entries)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to persist connectivity transition", e)
                }
            }
        }
    }
}
