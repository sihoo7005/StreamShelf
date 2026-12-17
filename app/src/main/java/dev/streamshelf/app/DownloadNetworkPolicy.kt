package dev.streamshelf.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

object DownloadNetworkPolicy {
    private const val PREFS = "download_network"
    private const val WIFI_ONLY = "wifi_only"

    fun wifiOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(WIFI_ONLY, false)

    fun setWifiOnly(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(WIFI_ONLY, enabled).apply()
    }

    fun allowed(context: Context): Boolean {
        if (!wifiOnly(context)) return true
        return runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }
}
