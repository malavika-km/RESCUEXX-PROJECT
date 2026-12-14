package com.resquex.app.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat

class LocationHelper(private val context: Context) {

    fun getCurrentLocation(): Location? {

        val hasPermission =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) return null

        val locationManager =
            context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null

        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )

        return try {
            @Suppress("MissingPermission")
            providers
                .filter { provider ->
                    runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
                }
                .mapNotNull { provider ->
                    locationManager.getLastKnownLocation(provider)
                }
                .maxByOrNull { it.time }
        } catch (e: SecurityException) {
            null
        }
    }
}