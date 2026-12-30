package com.example.gpsmapcamera

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Looper
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class LocationTracker(
    private val context: Context,
    private val scope: CoroutineScope,
    private val landNoteProvider: () -> String,
    private val onMockLocationDetected: () -> Unit,
    private val onLocationUpdated: (Location, GeoStampData) -> Unit,
    private val onGeoDataResolved: (GeoStampData) -> Unit
) {
    companion object {
        private const val GEO_DATA_STALE_DISTANCE_METERS = 10f
    }

    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context)

    private var locationCallback: LocationCallback? = null
    private var pendingGeoLocation: Location? = null
    private var geoDataUpdateJob: Job? = null

    var latestLocation: Location? = null
        private set

    var latestGeoData: GeoStampData? = null
        private set

    @SuppressLint("MissingPermission")
    fun startUpdates() {
        stopUpdates()
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 800L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        val cb = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                if (GeoLocationHelper.isLocationMocked(loc)) {
                    latestLocation = null
                    onMockLocationDetected()
                    return
                }
                latestLocation = loc
                refreshPreviewAndGeocode(loc)
            }
        }
        locationCallback = cb
        fusedLocationClient.requestLocationUpdates(req, cb, Looper.getMainLooper())
    }

    fun stopUpdates() {
        locationCallback?.let { fusedLocationClient.removeLocationUpdates(it) }
        locationCallback = null
    }

    fun refreshPreviewAndGeocode(loc: Location) {
        val previewData = GeoLocationHelper.buildLivePreviewData(loc, landNoteProvider())
        onLocationUpdated(loc, previewData)

        pendingGeoLocation = Location(loc)
        if (geoDataUpdateJob?.isActive == true) return

        geoDataUpdateJob = scope.launch {
            while (isActive) {
                val requestedLocation = pendingGeoLocation ?: break
                pendingGeoLocation = null
                val data = GeoLocationHelper.buildGeoData(
                    context,
                    requestedLocation,
                    landNoteProvider()
                )
                val currentLocation = latestLocation
                if (currentLocation != null &&
                    currentLocation.distanceTo(requestedLocation) < GEO_DATA_STALE_DISTANCE_METERS
                ) {
                    latestGeoData = data
                    onGeoDataResolved(data)
                }
            }
        }
    }
}
