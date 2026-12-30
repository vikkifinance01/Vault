package com.example.activity

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.CancellationSignal
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellIdentityNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.data.db.LocationLogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Captures a real device location snapshot combining available sources:
 * - GPS & Network fused provider (LocationManager)
 * - Connected Wi-Fi & nearby APs (WifiManager)
 * - Registered cellular towers (TelephonyManager.allCellInfo)
 *
 * Strictly checks runtime permissions (ACCESS_FINE_LOCATION / ACCESS_COARSE_LOCATION).
 */
object LocationSnapshotCollector {

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun hasFineLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun captureSnapshot(
        context: Context,
        reasonNote: String = "Snapshot"
    ): LocationLogEntry? = withContext(Dispatchers.IO) {
        if (!hasLocationPermission(context)) return@withContext null

        val now = System.currentTimeMillis()
        val fineGranted = hasFineLocationPermission(context)
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

        val gpsLoc = if (fineGranted) getBestLocation(context, locationManager, LocationManager.GPS_PROVIDER) else null
        val netLoc = getBestLocation(context, locationManager, LocationManager.NETWORK_PROVIDER)
        val passiveLoc = getBestLocation(context, locationManager, LocationManager.PASSIVE_PROVIDER)

        val chosenLoc = listOfNotNull(gpsLoc, netLoc, passiveLoc)
            .minByOrNull { loc ->
                // Prefer fresh fixes with lower accuracy error radius.
                val agePenalty = ((now - loc.time).coerceAtLeast(0L) / 60_000L) * 25f
                loc.accuracy + agePenalty
            }

        val cellSummary = if (fineGranted) readCellTowers(context) else "Needs precise location"
        val wifiSummary = readWifiSummary(context, fineGranted)

        val lat = chosenLoc?.latitude
        val lng = chosenLoc?.longitude
        val accuracy = chosenLoc?.takeIf { it.hasAccuracy() }?.accuracy
        val provider = chosenLoc?.provider?.uppercase(Locale.US).orEmpty()

        val sourceLabel = when {
            provider == "GPS" -> "GPS"
            provider == "NETWORK" -> "WIFI_NETWORK"
            lat != null -> provider.ifBlank { "PASSIVE" }
            cellSummary.isNotBlank() && !cellSummary.startsWith("Needs") -> "CELL_TOWER"
            wifiSummary.isNotBlank() -> "WIFI"
            else -> "UNAVAILABLE"
        }

        val mapsUrl = if (lat != null && lng != null) {
            "https://maps.google.com/?q=${"%.6f".format(Locale.US, lat)},${"%.6f".format(Locale.US, lng)}"
        } else {
            ""
        }

        val address = if (lat != null && lng != null) {
            reverseGeocode(context, lat, lng)
        } else {
            ""
        }

        val detail = buildString {
            append(reasonNote)
            if (gpsLoc != null) append(" · GPS=${"%.5f".format(Locale.US, gpsLoc.latitude)},${"%.5f".format(Locale.US, gpsLoc.longitude)} (±${gpsLoc.accuracy.toInt()}m)")
            if (netLoc != null) append(" · Net/Wi-Fi=${"%.5f".format(Locale.US, netLoc.latitude)},${"%.5f".format(Locale.US, netLoc.longitude)} (±${netLoc.accuracy.toInt()}m)")
        }

        LocationLogEntry(
            timestampMs = now,
            dateKey = ActivityClassifier.dateKeyOf(now),
            source = sourceLabel,
            latitude = lat,
            longitude = lng,
            accuracyMeters = accuracy,
            providerInfo = provider.ifBlank { "Tower/Wi-Fi only" },
            cellTowerSummary = cellSummary,
            wifiSummary = wifiSummary,
            address = address,
            mapsUrl = mapsUrl,
            detail = detail
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun getBestLocation(context: Context, lm: LocationManager?, provider: String): Location? {
        if (lm == null) return null
        val enabled = try {
            lm.isProviderEnabled(provider)
        } catch (_: Exception) {
            false
        }
        val last = try {
            lm.getLastKnownLocation(provider)
        } catch (_: Exception) {
            null
        }
        val freshEnough = last != null && (System.currentTimeMillis() - last.time) < 2 * 60_000L
        if (freshEnough || !enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.R || provider == LocationManager.PASSIVE_PROVIDER) {
            return last
        }
        val live = withTimeoutOrNull(4_500L) {
            suspendCancellableCoroutine { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    lm.getCurrentLocation(
                        provider,
                        signal,
                        ContextCompat.getMainExecutor(context)
                    ) { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
        return live ?: last
    }

    @SuppressLint("MissingPermission")
    private fun readCellTowers(context: Context): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return ""
        return try {
            val cells = tm.allCellInfo.orEmpty()
            val formatted = cells
                .filter { it.isRegistered }
                .ifEmpty { cells.take(2) }
                .take(3)
                .mapNotNull { info ->
                    when (info) {
                        is CellInfoLte -> {
                            val id = info.cellIdentity
                            val dbm = info.cellSignalStrength.dbm
                            "LTE MCC=${id.mccString ?: "?"} MNC=${id.mncString ?: "?"} TAC=${id.tac} CI=${id.ci} (${dbm}dBm)"
                        }
                        is CellInfoGsm -> {
                            val id = info.cellIdentity
                            val dbm = info.cellSignalStrength.dbm
                            "GSM MCC=${id.mccString ?: "?"} MNC=${id.mncString ?: "?"} LAC=${id.lac} CID=${id.cid} (${dbm}dBm)"
                        }
                        is CellInfoWcdma -> {
                            val id = info.cellIdentity
                            val dbm = info.cellSignalStrength.dbm
                            "WCDMA MCC=${id.mccString ?: "?"} MNC=${id.mncString ?: "?"} LAC=${id.lac} CID=${id.cid} (${dbm}dBm)"
                        }
                        else -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info is CellInfoNr) {
                                val id = info.cellIdentity as? CellIdentityNr
                                val dbm = info.cellSignalStrength.dbm
                                if (id != null) {
                                    "5G NR MCC=${id.mccString ?: "?"} MNC=${id.mncString ?: "?"} TAC=${id.tac} NCI=${id.nci} (${dbm}dBm)"
                                } else null
                            } else null
                        }
                    }
                }
            formatted.joinToString(" | ")
        } catch (_: SecurityException) {
            ""
        } catch (_: Exception) {
            ""
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun readWifiSummary(context: Context, fineGranted: Boolean): String {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return ""
        val parts = mutableListOf<String>()
        try {
            val info = wm.connectionInfo
            if (info != null && info.networkId != -1) {
                val ssid = info.ssid?.removePrefix("\"")?.removeSuffix("\"")
                    ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
                val bssid = info.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
                val label = buildString {
                    append("Connected: ")
                    append(ssid ?: "Wi-Fi")
                    if (bssid != null) append(" ($bssid)")
                    append(" ${info.rssi}dBm")
                }
                parts.add(label)
            }
        } catch (_: Exception) {
        }
        if (fineGranted) {
            try {
                val nearby = wm.scanResults.orEmpty()
                    .sortedByDescending { it.level }
                    .take(4)
                    .mapNotNull { sr ->
                        val bssid = sr.BSSID?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val ssid = sr.SSID?.takeIf { it.isNotBlank() } ?: "Hidden"
                        "$ssid [$bssid] ${sr.level}dBm"
                    }
                if (nearby.isNotEmpty()) {
                    parts.add("Nearby: ${nearby.joinToString(", ")}")
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        return parts.joinToString(" | ")
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(context: Context, lat: Double, lng: Double): String {
        return try {
            if (!Geocoder.isPresent()) return ""
            val geocoder = Geocoder(context, Locale.getDefault())
            val results = geocoder.getFromLocation(lat, lng, 1)
            results?.firstOrNull()?.getAddressLine(0).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
}
