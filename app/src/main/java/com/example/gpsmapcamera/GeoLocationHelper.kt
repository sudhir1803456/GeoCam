package com.example.gpsmapcamera

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.os.Build
import com.google.openlocationcode.OpenLocationCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume

data class GeoStampData(
    val cityTitle: String,
    val fullAddress: String,
    val coordinates: String,
    val timestamp: String,
    val note: String
)

object GeoLocationHelper {
    private var lastGeocodedLoc: Location? = null
    private var cachedAddress: Address? = null

    fun isLocationMocked(location: Location): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) location.isMock
        else @Suppress("DEPRECATION") location.isFromMockProvider
    }

    suspend fun buildGeoData(context: Context, location: Location, landNote: String): GeoStampData {
        val lat = location.latitude
        val lon = location.longitude
        val plusCode = OpenLocationCode.encode(lat, lon, 11)
        val coordsText = String.format(Locale.US, "Lat %.6f° Long %.6f°", lat, lon)
        val sdf = SimpleDateFormat("EEEE, dd/MM/yyyy hh:mm a 'GMT' XXX", Locale.ENGLISH).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }

        val movedDist = lastGeocodedLoc?.distanceTo(location) ?: Float.MAX_VALUE
        val address = if (cachedAddress != null && movedDist < 10f) {
            cachedAddress
        } else {
            val fresh = fetchAddressSafely(context, lat, lon)
            if (fresh != null) {
                cachedAddress = fresh
                lastGeocodedLoc = location
            }
            fresh ?: cachedAddress
        }

        val cityTitle = if (address != null) {
            "${address.locality ?: address.subAdminArea ?: "Bihar"}, ${address.adminArea ?: "Bihar"}, ${address.countryName ?: "India"} 🇮🇳"
        } else "Bihar, India 🇮🇳"

        val fullAddress = if (address != null) {
            "$plusCode, ${address.locality ?: ""}, ${address.adminArea ?: "Bihar"} ${address.postalCode ?: ""}, ${address.countryName ?: "India"}".replace(Regex("\\s+"), " ")
        } else "$plusCode, Bihar, India"

        val finalNote = if (landNote.isBlank()) "Note : Geo-Tagged Property Photo" else "Note : $landNote"
        return GeoStampData(cityTitle, fullAddress, coordsText, sdf.format(Date()), finalNote)
    }

    private suspend fun fetchAddressSafely(context: Context, lat: Double, lon: Double): Address? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.ENGLISH)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine { cont ->
                geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) { cont.resume(addresses.firstOrNull()) }
                    override fun onError(errorMessage: String?) { cont.resume(null) }
                })
            }
        } else withContext(Dispatchers.IO) {
            try { @Suppress("DEPRECATION") geocoder.getFromLocation(lat, lon, 1)?.firstOrNull() } catch (e: Exception) { null }
        }
    }
}
