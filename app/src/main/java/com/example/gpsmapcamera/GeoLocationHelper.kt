package com.example.gpsmapcamera

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.google.openlocationcode.OpenLocationCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

data class GeoStampData(
    val cityTitle: String,
    val fullAddress: String,
    val coordinates: String,
    val timestamp: String,
    val note: String
)

object GeoLocationHelper {
    private const val TAG = "GeoCam"
    private const val ADDRESS_REFRESH_DISTANCE_METERS = 25f
    private const val ADDRESS_RETRY_INTERVAL_MS = 30_000L

    private val addressMutex = Mutex()
    private var cachedAddress: Address? = null
    private var lastAddressAttemptLocation: Location? = null
    private var lastAddressAttemptTimeMs = 0L

    fun isLocationMocked(location: Location): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) location.isMock
        else @Suppress("DEPRECATION") location.isFromMockProvider
    }

    suspend fun buildGeoData(context: Context, location: Location, landNote: String): GeoStampData {
        return createGeoData(location, landNote, resolveAddress(context, location))
    }

    fun buildLivePreviewData(location: Location, landNote: String): GeoStampData =
        createGeoData(location, landNote, address = null)

    private fun createGeoData(
        location: Location,
        landNote: String,
        address: Address?
    ): GeoStampData {
        val lat = location.latitude
        val lon = location.longitude
        val plusCode = OpenLocationCode.encode(lat, lon, 11)
        val coordsText = String.format(Locale.US, "Lat %.6f° Long %.6f°", lat, lon)
        val sdf = SimpleDateFormat("EEEE, dd/MM/yyyy hh:mm a 'GMT' XXX", Locale.ENGLISH).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }

        val cityTitle = if (address != null) {
            "${address.locality ?: address.subAdminArea ?: "Bihar"}, ${address.adminArea ?: "Bihar"}, ${address.countryName ?: "India"} 🇮🇳"
        } else "Bihar, India 🇮🇳"

        val fullAddress = if (address != null) {
            "$plusCode, ${address.locality ?: ""}, ${address.adminArea ?: "Bihar"} ${address.postalCode ?: ""}, ${address.countryName ?: "India"}".replace(Regex("\\s+"), " ")
        } else "$plusCode, Bihar, India"

        val finalNote = if (landNote.isBlank()) "Note : Geo-Tagged Photo" else "Note : $landNote"
        return GeoStampData(cityTitle, fullAddress, coordsText, sdf.format(Date()), finalNote)
    }

    private suspend fun resolveAddress(context: Context, location: Location): Address? =
        addressMutex.withLock {
            val now = SystemClock.elapsedRealtime()
            val lastAttempt = lastAddressAttemptLocation
            val movedSinceAttempt = lastAttempt?.distanceTo(location) ?: Float.MAX_VALUE
            val retryElapsed = now - lastAddressAttemptTimeMs >= ADDRESS_RETRY_INTERVAL_MS
            val shouldLookup = lastAttempt == null ||
                movedSinceAttempt >= ADDRESS_REFRESH_DISTANCE_METERS ||
                (cachedAddress == null && retryElapsed)

            if (!shouldLookup) return@withLock cachedAddress

            lastAddressAttemptLocation = Location(location)
            lastAddressAttemptTimeMs = now
            fetchAddressSafely(context, location.latitude, location.longitude)?.also {
                cachedAddress = it
            } ?: cachedAddress
        }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun fetchAddressSafely(context: Context, lat: Double, lon: Double): Address? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.ENGLISH)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            cont.tryResume(addresses.firstOrNull())?.let(cont::completeResume)
                        }

                        override fun onError(errorMessage: String?) {
                            cont.tryResume(null)?.let(cont::completeResume)
                        }
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Geocoding request failed", e)
                null
            }
        } else withContext(Dispatchers.IO) {
            try {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Geocoding request failed", e)
                null
            }
        }
    }
}
