package io.heckel.ntfy.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.net.ConnectivityManager
import android.net.Network
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.android.material.color.DynamicColors
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.firebase.DeviceRegistrar
import io.heckel.ntfy.service.SubscriberServiceManager
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class Application : Application() {
    val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val repository by lazy {
        val repository = Repository.getInstance(applicationContext)
        if (repository.getRecordLogs()) {
            Log.setRecord(true)
        }
        repository
    }

    override fun onCreate() {
        super.onCreate()
        if (repository.getDynamicColorsEnabled()) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }

        // Apply the persisted dark mode setting before any Activity is created. Activities
        // can be cold-started from entry points that never run MainActivity, e.g. tapping a
        // notification opens DetailActivity directly (via TaskStackBuilder's parent stack).
        // If the mode is only applied in MainActivity, such an activity inflates with the
        // system-default (light) theme while adapter colors (which read the setting from the
        // Repository directly) render dark, resulting in a half-light/half-dark UI.
        AppCompatDelegate.setDefaultNightMode(repository.getDarkMode())

        registerNetworkCallback()
        registerDeviceRegistrar()
        applyManagedConfig()
        // System broadcast, so it still arrives with RECEIVER_NOT_EXPORTED
        ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = applyManagedConfig()
        }, IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    // Managed configuration from a device owner / MDM wins over the user's default server, see res/xml/app_restrictions.xml
    private fun applyManagedConfig() {
        val restrictions = (getSystemService(RESTRICTIONS_SERVICE) as RestrictionsManager).applicationRestrictions
        val defaultBaseUrl = restrictions.getString(MANAGED_DEFAULT_BASE_URL)
        if (!defaultBaseUrl.isNullOrBlank() && defaultBaseUrl != repository.getDefaultBaseUrl()) {
            Log.i(TAG, "Applying managed default server $defaultBaseUrl")
            repository.setDefaultBaseUrl(defaultBaseUrl)
        }
    }

    private fun registerDeviceRegistrar() {
        // Subscriptions and users are part of the device registration, and it is refreshed when the app comes
        // to the foreground (a no-op in the F-Droid flavor, see DeviceRegistrar)
        val registrar = DeviceRegistrar.getInstance(this)
        registrar.scheduleRefresh()
        repository.deviceStateListener = { registrar.stateChanged() }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                registrar.appBecameActive()
            }
        })
    }

    private fun registerNetworkCallback() {
        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            // If there's already a default network at registration time, registerDefaultNetworkCallback
            // will deliver an initial onAvailable for it. That's not a real transition, so skip the
            // first onAvailable in that case to avoid a spurious reconnect on every cold start.
            private var skipInitialAvailable = connectivityManager.activeNetwork != null

            override fun onAvailable(network: Network) {
                if (skipInitialAvailable) {
                    skipInitialAvailable = false
                    Log.d(TAG, "Skipping initial onAvailable for pre-existing default network ($network)")
                    return
                }
                // Force reconnect of all WebSocket/JSON connections so they're rebound to the new
                // default network. This catches Wi-Fi <-> cellular handoffs and similar transitions
                // where the underlying socket is bound to a network that's no longer the default.
                // Without this, broken connections would only be detected via the (potentially
                // long) ping/pong timeout.
                Log.i(TAG, "Default network available ($network); forcing reconnect of all connections")
                ioScope.launch {
                    repository.getSubscriptions()
                        .map { it.baseUrl }
                        .distinct()
                        .forEach { repository.incrementConnectionForceReconnectVersion(it) }
                    SubscriberServiceManager.refresh(this@Application)
                }
            }
            override fun onLost(network: Network) {
                // Once we've observed a loss, any subsequent onAvailable is a real transition.
                skipInitialAvailable = false
                Log.i(TAG, "Default network lost ($network); refreshing subscriber service")
                SubscriberServiceManager.refresh(this@Application)
            }
        })
    }

    companion object {
        private const val TAG = "NtfyApplication"
        private const val MANAGED_DEFAULT_BASE_URL = "default_base_url"
    }
}
