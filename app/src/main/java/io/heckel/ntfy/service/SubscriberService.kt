package io.heckel.ntfy.service

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.ConnectionState
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.NotificationDispatcher
import io.heckel.ntfy.ui.Colors
import io.heckel.ntfy.ui.MainActivity
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.isNetworkAvailable
import io.heckel.ntfy.util.shortUrl
import io.heckel.ntfy.util.topicUrl
import io.heckel.ntfy.work.AccountSyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

/**
 * The subscriber service manages the foreground service for instant delivery.
 *
 * This should be so easy but it's a hot mess due to all the Android restrictions, and all the hoops you have to jump
 * through to make your service not die or restart.
 *
 * Cliff notes:
 * - If the service is running, we keep one connection per base URL open (we group all topics together)
 * - Incoming notifications are immediately forwarded and broadcasted
 *
 * "Trying to keep the service running" cliff notes:
 * - The foreground service is STICKY, so it is restarted by Android if it's killed
 * - On destroy (onDestroy), we send a broadcast to AutoRestartReceiver (see AndroidManifest.xml) which will schedule
 *   a one-off AutoRestartWorker to restart the service (this is weird, but necessary because services started from
 *   receivers are apparently low priority, see the gist below for details)
 * - The MainActivity schedules a periodic worker (AutoRestartWorker) which restarts the service
 * - FCM receives keepalive message from the main ntfy.sh server, which broadcasts an intent to AutoRestartReceiver,
 *   which will schedule a one-off AutoRestartWorker to restart the service (see above)
 * - On boot, the BootStartReceiver is triggered to restart the service (see AndroidManifest.xml)
 *
 * This is all a hot mess, but you do what you gotta do.
 *
 * Largely modeled after this fantastic resource:
 * - https://robertohuertas.com/2019/06/29/android_foreground_services/
 * - https://github.com/robertohuertasm/endless-service/blob/master/app/src/main/java/com/robertohuertas/endless/EndlessService.kt
 * - https://gist.github.com/varunon9/f2beec0a743c96708eb0ef971a9ff9cd
 */
class SubscriberService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var isServiceStarted = false
    private val repository by lazy { (application as Application).repository }
    private val dispatcher by lazy { NotificationDispatcher(this, repository) }
    private val api by lazy { ApiService(this) }
    private val connections = ConcurrentHashMap<ConnectionId, Connection>()
    private var notificationManager: NotificationManager? = null
    private var serviceNotification: Notification? = null
    private var startForegroundAccepted = false // Whether Android has accepted a startForeground() call (it may still have ignored it, or demoted the service since)
    private val refreshMutex = Mutex() // Ensure refreshConnections() is only run one at a time

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand executed with startId: $startId")

        // Every start has to be answered with startForeground(), not only the one that created the service:
        // Android expects it after each Context.startForegroundService() that finds the service outside of
        // the foreground, and crashes the app with ForegroundServiceDidNotStartInTimeException 30 seconds
        // later if it does not happen. A running service can be outside of the foreground, e.g. because
        // Android demoted it when a background restricted app left the screen. See #1520.
        if (!enterForeground()) {
            // stopSelf(startId) and not stopSelf(): if another start arrived in the meantime, Android keeps
            // the service, and that start gets its own answer. Stopping the service while a
            // startForegroundService() call is unanswered crashes the app the same way.
            Log.w(TAG, "Not allowed to run in the foreground, stopping (startId: $startId)")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (intent != null) {
            Log.d(TAG, "using an intent with action ${intent.action}")
            when (intent.action) {
                Action.START.name -> startService()
                Action.STOP.name -> stopService()
                else -> Log.w(TAG, "This should never happen. No action in the received intent")
            }
        } else {
            Log.d(TAG, "with a null intent. It has been probably restarted by the system.")
        }
        return START_STICKY // restart if system kills the service
    }

    override fun onCreate() {
        super.onCreate()

        Log.init(this) // Init logs in all entry points
        Log.d(TAG, "Subscriber service has been created")

        val title = getString(R.string.channel_subscriber_notification_title)
        val text = if (BuildConfig.FIREBASE_AVAILABLE) {
            getString(R.string.channel_subscriber_notification_instant_text)
        } else {
            getString(R.string.channel_subscriber_notification_noinstant_text)
        }
        notificationManager = createNotificationChannel()
        serviceNotification = createNotification(title, text)
    }

    /**
     * Puts the service in the foreground by calling startForeground() with the current notification.
     * This is called for every start, see onStartCommand().
     *
     * Returns false if Android does not allow the service to be in the foreground, and it has never been
     * there. The service has to stop then.
     */
    private fun enterForeground(): Boolean {
        val notification = serviceNotification ?: return false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_SERVICE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_SERVICE_ID, notification)
            }
            startForegroundAccepted = true
        } catch (e: Exception) {
            // On Android 12+, starting a foreground service from the background is restricted.
            // ForegroundServiceStartNotAllowedException is thrown when the app is in the background.
            // This should not happen if the battery optimization exemption was granted by the user.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                // If the service has been in the foreground before, it either still is (Android checks the
                // app state again for every further startForeground() call), or Android demoted it and
                // stops it when the app becomes idle. Either way there is nothing to stop here.
                Log.w(TAG, "Cannot start foreground service from background: ${e.message}")
                return startForegroundAccepted
            }
            Log.w(TAG, "Failed to start foreground: ${e.message}")
            // Don't rethrow: let the service continue and hope for the best,
            // or Android will kill it. Either way, we don't crash the app (see #1520).
        }

        // For a background restricted app (battery usage "Restricted"), Android ignores startForeground()
        // without an error unless the app is on screen. The service then runs as a plain background service.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isBackgroundRestricted) {
            Log.w(TAG, "App is background restricted, Android does not keep the service in the foreground")
        }
        return true
    }

    override fun onDestroy() {
        Log.d(TAG, "Subscriber service has been destroyed")
        stopService()
        sendBroadcast(Intent(this, AutoRestartReceiver::class.java)) // Restart it if necessary!
        super.onDestroy()
    }

    private fun startService() {
        if (isServiceStarted) {
            refreshConnections()
            return
        }
        Log.d(TAG, "Starting the foreground service task")
        isServiceStarted = true
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager).run {
            newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        }
        refreshConnections()
    }

    private fun stopService() {
        Log.d(TAG, "Stopping the foreground service")

        // Cancelling all remaining jobs and open HTTP calls
        connections.values.forEach { connection -> connection.close() }
        connections.clear()

        // Releasing wake-lock and stopping ourselves
        try {
            wakeLock?.let {
                // Release all acquire()
                while (it.isHeld) {
                    it.release()
                }
            }
            wakeLock = null
            stopForeground(true)
            stopSelf()
        } catch (e: Exception) {
            Log.d(TAG, "Service stopped without being started: ${e.message}")
        }

        isServiceStarted = false
    }

    private fun refreshConnections() {
        GlobalScope.launch(Dispatchers.IO) {
            if (!refreshMutex.tryLock()) {
                Log.d(TAG, "Refreshing subscriptions already in progress. Skipping.")
                return@launch
            }
            try {
                reallyRefreshConnections()
            } finally {
                refreshMutex.unlock()
            }
        }
    }

    /**
     * Start/stop connections based on the desired state
     * It is guaranteed that only one of function is run at a time (see mutex above).
     */
    private suspend fun reallyRefreshConnections() {
        // If the device has no network (airplane mode, offline, etc.), do NOT open connections.
        // Instead close any open connections and update the foreground notification, keeping the
        // foreground service ALIVE (see #1709). Stopping it here would force a fresh background
        // foreground-service start when network returns, which Android 12+ forbids for apps without a
        // battery-optimization exemption. On network return, Application's callback calls refresh()
        // again and we reconnect via the normal path below.
        if (!isNetworkAvailable(this)) {
            Log.d(TAG, "No network available, closing all connections and waiting for network")
            connections.values.forEach { connection -> connection.close() }
            connections.clear()
            val title = getString(R.string.channel_subscriber_notification_no_network_title)
            val text = getString(R.string.channel_subscriber_notification_no_network_text)
            serviceNotification = createNotification(title, text)
            notificationManager?.notify(NOTIFICATION_SERVICE_ID, serviceNotification)
            return
        }

        // Group instant subscriptions by base URL, there is only one connection per base URL
        val instantSubscriptions = repository.getSubscriptions().filter { s -> s.instant }
        val activeConnectionIds = connections.keys().toList().toSet()
        val connectionProtocol = repository.getConnectionProtocol()
        val desiredConnectionIds = repository.getInstantSubscriptionsWithSync() // Set<ConnectionId>; incl. the ntfy account's sync topic
            .groupBy { s -> s.baseUrl }
            .map { (baseUrl, subs) ->
                // Create a unique connection ID for each base URL. Each change in the connection ID will
                // trigger a new connection, and close existing connections. We want to make sure that when the
                // connection protocol (JSON/WS), the user or the custom headers are updated, that we kill existing
                // connections and start new ones.
                val credentialsHash = repository.getUser(baseUrl)?.let { "${it.username}:${it.password}".hashCode() } ?: 0
                val headersHash = repository.getCustomHeaders(baseUrl)
                    .sortedBy { "${it.name}:${it.value}" }
                    .joinToString(",") { "${it.name}:${it.value}" }
                    .hashCode()
                val trustedCertsHash = repository.getTrustedCertificate(baseUrl)?.hashCode() ?: 0
                val clientCertHash = repository.getClientCertificate(baseUrl)?.hashCode() ?: 0
                val connectionForceReconnectVersion = repository.getConnectionForceReconnectVersion(baseUrl)
                ConnectionId(
                    baseUrl = baseUrl,
                    topicsToSubscriptionIds = subs.associate { s -> s.topic to s.id },
                    connectionProtocol = connectionProtocol,
                    credentialsHash = credentialsHash,
                    headersHash = headersHash,
                    trustedCertsHash = trustedCertsHash,
                    clientCertHash = clientCertHash,
                    connectionForceReconnectVersion = connectionForceReconnectVersion
                )
            }
            .toSet()
        val newConnectionIds = desiredConnectionIds.subtract(activeConnectionIds)
        val obsoleteConnectionIds = activeConnectionIds.subtract(desiredConnectionIds)
        val match = activeConnectionIds == desiredConnectionIds

        Log.d(TAG, "Refreshing subscriptions")
        Log.d(TAG, "- Desired connections: $desiredConnectionIds")
        Log.d(TAG, "- Active connections: $activeConnectionIds")
        Log.d(TAG, "- New connections: $newConnectionIds")
        Log.d(TAG, "- Obsolete connections: $obsoleteConnectionIds")
        Log.d(TAG, "- Match? --> $match")

        if (match) {
            Log.d(TAG, "- No action required.")
            return
        }

        // Open new connections
        newConnectionIds.forEach { connectionId ->
            val serviceActive = { isServiceStarted }
            val user = repository.getUser(connectionId.baseUrl)
            val customHeaders = repository.getCustomHeaders(connectionId.baseUrl)
            val connection = if (connectionId.connectionProtocol == Repository.CONNECTION_PROTOCOL_WS) {
                val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
                val httpClient = HttpUtil.wsClient(this, connectionId.baseUrl)
                WsConnection(connectionId, repository, httpClient, user, customHeaders, ::onConnectionDetailsChanged, ::onNotificationReceived, alarmManager)
            } else {
                JsonConnection(connectionId, repository, api, user, ::onConnectionDetailsChanged, ::onNotificationReceived, serviceActive)
            }
            connections[connectionId] = connection
            connection.start()
        }

        // Close connections without subscriptions
        obsoleteConnectionIds.forEach { connectionId ->
            val connection = connections.remove(connectionId)
            connection?.close()
        }
        // Update foreground service notification popup
        if (connections.isNotEmpty()) {
            val title = getString(R.string.channel_subscriber_notification_title)
            val text = if (BuildConfig.FIREBASE_AVAILABLE) {
                when (instantSubscriptions.size) {
                    1 -> getString(R.string.channel_subscriber_notification_instant_text_one)
                    2 -> getString(R.string.channel_subscriber_notification_instant_text_two)
                    3 -> getString(R.string.channel_subscriber_notification_instant_text_three)
                    4 -> getString(R.string.channel_subscriber_notification_instant_text_four)
                    5 -> getString(R.string.channel_subscriber_notification_instant_text_five)
                    6 -> getString(R.string.channel_subscriber_notification_instant_text_six)
                    else -> getString(R.string.channel_subscriber_notification_instant_text_more, instantSubscriptions.size)
                }
            } else {
                when (instantSubscriptions.size) {
                    1 -> getString(R.string.channel_subscriber_notification_noinstant_text_one)
                    2 -> getString(R.string.channel_subscriber_notification_noinstant_text_two)
                    3 -> getString(R.string.channel_subscriber_notification_noinstant_text_three)
                    4 -> getString(R.string.channel_subscriber_notification_noinstant_text_four)
                    5 -> getString(R.string.channel_subscriber_notification_noinstant_text_five)
                    6 -> getString(R.string.channel_subscriber_notification_noinstant_text_six)
                    else -> getString(R.string.channel_subscriber_notification_noinstant_text_more, instantSubscriptions.size)
                }
            }
            serviceNotification = createNotification(title, text)
            notificationManager?.notify(NOTIFICATION_SERVICE_ID, serviceNotification)
        }
    }

    private fun onConnectionDetailsChanged(baseUrl: String, state: ConnectionState, throwable: Throwable?, nextRetryTime: Long) {
        repository.updateConnectionDetails(baseUrl, state, throwable, nextRetryTime)
        if (state == ConnectionState.CONNECTED) {
            maybeAutoDismissConnectionAlert()
            if (repository.getSyncSubscription()?.baseUrl == baseUrl) {
                AccountSyncWorker.syncSoon(this) // Account changes made while disconnected are not replayed
            }
        } else if (throwable != null) {
            maybeShowConnectionAlert()
        }
    }

    private fun maybeShowConnectionAlert() {
        val thresholdSeconds = repository.getConnectionAlertSeconds()
        if (thresholdSeconds <= 0L) return

        // Don't show alert if the device has no network connectivity (e.g. airplane mode)
        if (!isNetworkAvailable(this)) return

        // Check snooze
        val now = System.currentTimeMillis()
        val snoozeUntil = repository.getConnectionAlertSnoozeUntilTime()
        if (snoozeUntil > now) return

        // Check if any connection has been in error for longer than the threshold
        val thresholdMillis = thresholdSeconds * 1000L
        val allDetails = repository.getConnectionDetails()
        val disconnectedUrls = allDetails.filter { (_, details) ->
            details.disconnectedSince > 0L &&
                (now - details.disconnectedSince) >= thresholdMillis
        }.keys

        if (disconnectedUrls.isNotEmpty()) {
            // Only post the alert if it isn't already showing. maybeShowConnectionAlert() runs on
            // every connection retry (~every 2-3 min while a server is down), and re-posting the
            // same notification re-triggers it: some OEMs (e.g. ColorOS) wake the screen / re-alert
            // on each notify() despite FLAG_ONLY_ALERT_ONCE. We refresh it only after it's been
            // cleared (recovery, snooze, or dismiss), so an ongoing outage alerts exactly once.
            val alreadyShowing = notificationManager?.activeNotifications?.any {
                it.id == NOTIFICATION_CONNECTION_ALERT_ID
            } == true
            if (!alreadyShowing) {
                val thresholdMinutes = (thresholdSeconds / 60).toInt()
                showConnectionAlertNotification(disconnectedUrls, thresholdMinutes)
            }
        }
    }

    private fun maybeAutoDismissConnectionAlert() {
        val allDetails = repository.getConnectionDetails()
        val anyStillDisconnected = allDetails.any { (_, details) ->
            details.disconnectedSince > 0L
        }
        if (!anyStillDisconnected) {
            notificationManager?.cancel(NOTIFICATION_CONNECTION_ALERT_ID)
        }
    }

    private fun showConnectionAlertNotification(disconnectedUrls: Set<String>, thresholdMinutes: Int) {
        val text = if (disconnectedUrls.size == 1) {
            getString(R.string.connection_alert_text_one, shortUrl(disconnectedUrls.first()), thresholdMinutes)
        } else {
            getString(R.string.connection_alert_text_multiple, disconnectedUrls.size, thresholdMinutes)
        }

        val contentIntent = PendingIntent.getActivity(this, REQUEST_CODE_CONTENT,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val snoozeShortIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_SNOOZE_SHORT,
            Intent(this, ConnectionAlertBroadcastReceiver::class.java).apply { action = CONNECTION_ALERT_ACTION_SNOOZE_SHORT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val snoozeLongIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_SNOOZE_LONG,
            Intent(this, ConnectionAlertBroadcastReceiver::class.java).apply { action = CONNECTION_ALERT_ACTION_SNOOZE_LONG },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val neverAlertIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_NEVER,
            Intent(this, ConnectionAlertBroadcastReceiver::class.java).apply { action = CONNECTION_ALERT_ACTION_NEVER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val deleteIntent = PendingIntent.getBroadcast(this, REQUEST_CODE_DISMISS,
            Intent(this, ConnectionAlertBroadcastReceiver::class.java).apply { action = CONNECTION_ALERT_ACTION_DISMISS },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification = NotificationCompat.Builder(this, NOTIFICATION_CONNECTION_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(Colors.notificationIcon(this))
            .setContentTitle(getString(R.string.connection_alert_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            .setDeleteIntent(deleteIntent)
            .addAction(NotificationCompat.Action.Builder(0, getString(R.string.connection_alert_action_snooze, CONNECTION_ALERT_SNOOZE_SHORT_HOURS), snoozeShortIntent).build())
            .addAction(NotificationCompat.Action.Builder(0, getString(R.string.connection_alert_action_snooze, CONNECTION_ALERT_SNOOZE_LONG_HOURS), snoozeLongIntent).build())
            .addAction(NotificationCompat.Action.Builder(0, getString(R.string.connection_alert_action_never), neverAlertIntent).build())
            .build()

        Log.d(TAG, "Showing connection alert notification")
        notificationManager?.notify(NOTIFICATION_CONNECTION_ALERT_ID, notification)
    }

    private fun onNotificationReceived(subscription: Subscription, notification: io.heckel.ntfy.db.Notification) {
        // A message on the ntfy account's sync topic is not a notification: the account changed on another device
        if (subscription.id == Repository.SYNC_SUBSCRIPTION_ID) {
            Log.d(TAG, "[${topicUrl(subscription.baseUrl, subscription.topic)}] Account changed, syncing")
            AccountSyncWorker.syncSoon(this)
            return
        }

        // Wakelock while notifications are being dispatched
        // Wakelocks are reference counted by default so that should work neatly here
        wakeLock?.acquire(NOTIFICATION_RECEIVED_WAKELOCK_TIMEOUT_MILLIS)

        val url = topicUrl(subscription.baseUrl, subscription.topic)
        Log.d(TAG, "[$url] Received notification: $notification")
        GlobalScope.launch(Dispatchers.IO) {
            // This logic is (partially) duplicated in
            // - Android: SubscriberService::onNotificationReceived()
            // - Android: FirebaseService::onMessageReceived()
            // - Web app: hooks.js:handleNotification()
            // - Web app: sw.js:handleMessage(), sw.js:handleMessageClear(), ...

            when (notification.event) {
                ApiService.EVENT_MESSAGE_CLEAR -> {
                    if (notification.sequenceId.isNotEmpty()) {
                        repository.markAsReadBySequenceId(subscription.id, notification.sequenceId)
                    }
                    repository.updateLastNotificationId(subscription.id, notification.id)
                    dispatcher.dispatch(subscription, notification)
                }
                ApiService.EVENT_MESSAGE_DELETE -> {
                    if (notification.sequenceId.isNotEmpty()) {
                        repository.markAsDeletedBySequenceId(subscription.id, notification.sequenceId)
                    }
                    repository.updateLastNotificationId(subscription.id, notification.id)
                    dispatcher.dispatch(subscription, notification)
                }
                ApiService.EVENT_MESSAGE -> {
                    repository.updateLastNotificationId(subscription.id, notification.id) // Stream reads move the cursor, even for duplicates
                    val added = repository.addNotification(notification)
                    if (added) {
                        dispatcher.dispatch(subscription, notification)
                    }
                }
            }
            wakeLock?.let { if (it.isHeld) { it.release() } }
        }
    }

    private fun createNotificationChannel(): NotificationManager {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channelName = getString(R.string.channel_subscriber_service_name) // Show's up in UI
        val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_LOW).let {
            it.setShowBadge(false) // Don't show long-press badge
            it
        }
        notificationManager.createNotificationChannel(channel)
        val connectionAlertChannelName = getString(R.string.channel_connection_alert_name)
        val connectionAlertChannel = NotificationChannel(NOTIFICATION_CONNECTION_ALERT_CHANNEL_ID, connectionAlertChannelName, NotificationManager.IMPORTANCE_DEFAULT)
        notificationManager.createNotificationChannel(connectionAlertChannel)
        return notificationManager
    }

    private fun createNotification(title: String, text: String): Notification {
        val pendingIntent: PendingIntent = Intent(this, MainActivity::class.java).let { notificationIntent ->
            PendingIntent.getActivity(this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_instant)
            .setColor(Colors.notificationIcon(this))
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setSound(null)
            .setShowWhen(false) // Don't show date/time
            .setOngoing(true) // Starting SDK 33 / Android 13, foreground notifications can be swiped away
            .setGroup(NOTIFICATION_GROUP_ID) // Do not group with other notifications
            .build()
    }

    override fun onBind(intent: Intent): IBinder? {
        return null // We don't provide binding, so return null
    }

    /* This re-schedules the task when the "Clear recent apps" button is pressed */
    override fun onTaskRemoved(rootIntent: Intent) {
        val restartServiceIntent = Intent(applicationContext, SubscriberService::class.java).also {
            it.setPackage(packageName)
        }
        val restartServicePendingIntent: PendingIntent =
            PendingIntent.getService(this, 1, restartServiceIntent, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        applicationContext.getSystemService(ALARM_SERVICE)
        val alarmService: AlarmManager = applicationContext.getSystemService(ALARM_SERVICE) as AlarmManager
        alarmService.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1000, restartServicePendingIntent)
    }

    /* This re-starts the service on reboot; see manifest */
    class BootStartReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d(TAG, "BootStartReceiver: onReceive called")
            SubscriberServiceManager.refresh(context)
        }
    }

    // We are starting MyService via a worker and not directly because since Android 7
    // (but officially since Lollipop!), any process called by a BroadcastReceiver
    // (only manifest-declared receiver) is run at low priority and hence eventually
    // killed by Android.
    class AutoRestartReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d(TAG, "AutoRestartReceiver: onReceive called")
            SubscriberServiceManager.refresh(context)
        }
    }

    class ConnectionAlertBroadcastReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d(TAG, "ConnectionAlertBroadcastReceiver: action=${intent.action}")
            val repository = Repository.getInstance(context)
            val notificationManager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            when (intent.action) {
                CONNECTION_ALERT_ACTION_DISMISS, CONNECTION_ALERT_ACTION_SNOOZE_SHORT -> {
                    repository.setConnectionAlertSnoozeUntilTime(System.currentTimeMillis() + CONNECTION_ALERT_SNOOZE_SHORT_MILLIS)
                    Toast.makeText(context, context.getString(R.string.connection_alert_snoozed_toast, CONNECTION_ALERT_SNOOZE_SHORT_HOURS), Toast.LENGTH_LONG).show()
                }
                CONNECTION_ALERT_ACTION_SNOOZE_LONG -> {
                    repository.setConnectionAlertSnoozeUntilTime(System.currentTimeMillis() + CONNECTION_ALERT_SNOOZE_LONG_MILLIS)
                    Toast.makeText(context, context.getString(R.string.connection_alert_snoozed_toast, CONNECTION_ALERT_SNOOZE_LONG_HOURS), Toast.LENGTH_LONG).show()
                }
                CONNECTION_ALERT_ACTION_NEVER -> {
                    repository.setConnectionAlertSeconds(Repository.CONNECTION_ALERT_NEVER)
                }
                else -> return
            }
            notificationManager.cancel(NOTIFICATION_CONNECTION_ALERT_ID)
        }
    }

    enum class Action {
        START,
        STOP
    }

    companion object {
        const val TAG = "NtfySubscriberService"
        const val SERVICE_START_WORKER_VERSION = BuildConfig.VERSION_CODE
        const val SERVICE_START_WORKER_WORK_NAME_PERIODIC = "NtfyAutoRestartWorkerPeriodic" // Do not change!

        private const val ONE_HOUR_SECONDS = 60 * 60L
        private const val ONE_HOUR_MILLIS = ONE_HOUR_SECONDS * 1000L

        private const val WAKE_LOCK_TAG = "SubscriberService:lock"
        private const val NOTIFICATION_CHANNEL_ID = "ntfy-subscriber"
        private const val NOTIFICATION_CONNECTION_ALERT_CHANNEL_ID = "ntfy-connection-alert"
        private const val NOTIFICATION_GROUP_ID = "io.heckel.ntfy.NOTIFICATION_GROUP_SERVICE"
        private const val NOTIFICATION_SERVICE_ID = 2586
        private const val NOTIFICATION_RECEIVED_WAKELOCK_TIMEOUT_MILLIS = 10 * 60 * 1000L /*10 minutes*/

        const val NOTIFICATION_CONNECTION_ALERT_ID = 2587
        private const val CONNECTION_ALERT_SNOOZE_SHORT_HOURS = 1
        private const val CONNECTION_ALERT_SNOOZE_SHORT_MILLIS = CONNECTION_ALERT_SNOOZE_SHORT_HOURS * ONE_HOUR_MILLIS
        private const val CONNECTION_ALERT_SNOOZE_LONG_HOURS = 8
        private const val CONNECTION_ALERT_SNOOZE_LONG_MILLIS = CONNECTION_ALERT_SNOOZE_LONG_HOURS * ONE_HOUR_MILLIS
        private const val CONNECTION_ALERT_ACTION_DISMISS = "io.heckel.ntfy.CONNECTION_ALERT_DISMISS"
        private const val CONNECTION_ALERT_ACTION_SNOOZE_SHORT = "io.heckel.ntfy.CONNECTION_ALERT_SNOOZE_SHORT"
        private const val CONNECTION_ALERT_ACTION_SNOOZE_LONG = "io.heckel.ntfy.CONNECTION_ALERT_SNOOZE_LONG"
        private const val CONNECTION_ALERT_ACTION_NEVER = "io.heckel.ntfy.CONNECTION_ALERT_NEVER"

        // Unique request codes for connection alert PendingIntents. These must be distinct so
        // that each PendingIntent is treated as a separate entry by the system.
        private const val REQUEST_CODE_CONTENT = 0
        private const val REQUEST_CODE_SNOOZE_SHORT = 1
        private const val REQUEST_CODE_SNOOZE_LONG = 2
        private const val REQUEST_CODE_NEVER = 3
        private const val REQUEST_CODE_DISMISS = 4
    }
}
