package io.heckel.ntfy.backup

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.heckel.ntfy.R
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.firebase.FirebaseMessenger
import io.heckel.ntfy.msg.NotificationService
import io.heckel.ntfy.util.CertUtil
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.topicUrl

class Backuper(val context: Context) {
    private val gson = Gson()
    private val resolver = context.applicationContext.contentResolver
    private val repository = (context.applicationContext as Application).repository
    private val messenger = FirebaseMessenger()
    private val notifier = NotificationService(context)

    suspend fun backup(uri: Uri, withSettings: Boolean = true, withSubscriptions: Boolean = true, withUsers: Boolean = true) {
        Log.d(TAG, "Backing up settings to file $uri")
        val outputStream = resolver.openOutputStream(uri, "wt") ?: throw Exception("Cannot open output stream")
        gson.newJsonWriter(outputStream.bufferedWriter(Charsets.UTF_8)).use { writer ->
            repository.withBackupSnapshot {
                val header = gson.toJsonTree(createBackupFile(withSettings, withSubscriptions, withUsers)).asJsonObject
                writer.beginObject()
                header.entrySet().forEach { (name, value) ->
                    writer.name(name)
                    gson.toJson(value, writer)
                }
                if (withSubscriptions) {
                    writer.name("notifications").beginArray()
                    repository.forEachBackupNotification { notification ->
                        gson.toJson(toBackupNotification(notification), Notification::class.java, writer)
                    }
                    writer.endArray()
                }
                writer.endObject()
            }
        }
        Log.d(TAG, "Backup done")
    }

    suspend fun restore(uri: Uri) {
        Log.d(TAG, "Restoring settings from file $uri")
        val (backupFile, hasNotifications) = readBackupMetadata(uri)
        if (backupFile.magic != FILE_MAGIC) {
            throw InvalidBackupFileException()
        }
        applySettings(backupFile.settings)
        applySubscriptions(backupFile.subscriptions)
        if (hasNotifications) {
            restoreNotifications(uri)
        }
        applyUsers(backupFile.users)
        applyTrustedCertificates(backupFile.trustedCertificates)
        applyClientCertificates(backupFile.clientCertificates)
        Log.d(TAG, "Restoring done")
    }

    fun settingsAsString(): String {
        val gson = GsonBuilder().setPrettyPrinting().create()
        return gson.toJson(createSettings())
    }

    private fun readBackupMetadata(uri: Uri): Pair<BackupFile, Boolean> {
        val inputStream = resolver.openInputStream(uri) ?: throw Exception("Cannot open input stream")
        inputStream.use { stream ->
            JsonReader(stream.bufferedReader(Charsets.UTF_8)).use { reader ->
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    throw InvalidBackupFileException()
                }
                var magic: String? = null
                var version = 0
                var settings: Settings? = null
                var subscriptions: List<Subscription>? = null
                var users: List<User>? = null
                var trustedCertificates: List<TrustedCertificateBackup>? = null
                var clientCertificates: List<ClientCertificateBackup>? = null
                var hasNotifications = false

                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "magic" -> magic = if (reader.peek() == JsonToken.NULL) { reader.nextNull(); null } else reader.nextString()
                        "version" -> version = if (reader.peek() == JsonToken.NULL) { reader.nextNull(); 0 } else reader.nextInt()
                        "settings" -> settings = gson.fromJson(reader, Settings::class.java)
                        "subscriptions" -> subscriptions = readList(reader, Subscription::class.java)
                        "notifications" -> {
                            if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull()
                            } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                hasNotifications = true
                                reader.skipValue()
                            } else {
                                throw InvalidBackupFileException()
                            }
                        }
                        "users" -> users = readList(reader, User::class.java)
                        "trustedCertificates" -> trustedCertificates = readList(reader, TrustedCertificateBackup::class.java)
                        "clientCertificates" -> clientCertificates = readList(reader, ClientCertificateBackup::class.java)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()

                return Pair(
                    BackupFile(
                        magic = magic ?: "",
                        version = version,
                        settings = settings,
                        subscriptions = subscriptions,
                        notifications = null,
                        users = users,
                        trustedCertificates = trustedCertificates,
                        clientCertificates = clientCertificates
                    ),
                    hasNotifications
                )
            }
        }
    }

    private fun <T> readList(reader: JsonReader, clazz: Class<T>): List<T>? {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull()
            return null
        }
        val list = mutableListOf<T>()
        reader.beginArray()
        while (reader.hasNext()) {
            list.add(gson.fromJson(reader, clazz))
        }
        reader.endArray()
        return list
    }

    private fun applySettings(settings: Settings?) {
        if (settings == null) {
            return
        }
        if (settings.minPriority != null) {
            repository.setMinPriority(settings.minPriority)
        }
        if (settings.autoDownloadMaxSize != null) {
            repository.setAutoDownloadMaxSize(settings.autoDownloadMaxSize)
        }
        if (settings.autoDeleteSeconds != null) {
            repository.setAutoDeleteSeconds(settings.autoDeleteSeconds)
        }
        if (settings.darkMode != null) {
            repository.setDarkMode(settings.darkMode)
        }
        if (settings.dynamicColors != null) {
            repository.setDynamicColorsEnabled(settings.dynamicColors)
        }
        if (settings.connectionProtocol != null) {
            repository.setConnectionProtocol(settings.connectionProtocol)
        }
        if (settings.broadcastEnabled != null) {
            repository.setBroadcastEnabled(settings.broadcastEnabled)
        }
        if (settings.recordLogs != null) {
            repository.setRecordLogsEnabled(settings.recordLogs)
        }
        if (settings.defaultBaseUrl != null) {
            repository.setDefaultBaseUrl(settings.defaultBaseUrl)
        }
        if (settings.mutedUntil != null) {
            repository.setGlobalMutedUntil(settings.mutedUntil)
        }
        if (settings.connectionAlertSeconds != null) {
            repository.setConnectionAlertSeconds(settings.connectionAlertSeconds)
        }
        if (settings.lastSharedTopics != null) {
            settings.lastSharedTopics.forEach { repository.addLastShareTopic(it) }
        }
    }

    private suspend fun applySubscriptions(subscriptions: List<Subscription>?) {
        if (subscriptions == null) {
            return
        }
        val appBaseUrl = context.getString(R.string.app_base_url)
        subscriptions.forEach { s ->
            try {
                // Add to database
                val subscription = io.heckel.ntfy.db.Subscription(
                    id = s.id,
                    baseUrl = s.baseUrl,
                    topic = s.topic,
                    instant = s.instant,
                    dedicatedChannels = s.dedicatedChannels,
                    mutedUntil = s.mutedUntil,
                    minPriority = s.minPriority ?: Repository.MIN_PRIORITY_USE_GLOBAL,
                    autoDelete = s.autoDelete ?: Repository.AUTO_DELETE_USE_GLOBAL,
                    insistent = s.insistent ?: Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
                    lastNotificationId = s.lastNotificationId,
                    icon = s.icon,
                    upAppId = s.upAppId,
                    upConnectorToken = s.upConnectorToken,
                    displayName = s.displayName,
                )
                repository.addSubscription(subscription)

                // Subscribe to Firebase topics
                if (s.baseUrl == appBaseUrl) {
                    messenger.subscribe(s.topic)
                }

                // Create dedicated channels
                if (s.dedicatedChannels) {
                    notifier.createSubscriptionNotificationChannels(subscription)
                    // TODO Backup/restore individual notification channel settings
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restore subscription ${s.id} (${topicUrl(s.baseUrl, s.topic)}): ${e.message}. Ignoring.", e)
            }
        }
    }

    private suspend fun restoreNotifications(uri: Uri) {
        val inputStream = resolver.openInputStream(uri) ?: throw Exception("Cannot open input stream")
        inputStream.use { stream ->
            JsonReader(stream.bufferedReader(Charsets.UTF_8)).use { reader ->
                val batch = ArrayList<io.heckel.ntfy.db.Notification>(RESTORE_BATCH_SIZE)
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "notifications") {
                        if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull()
                        } else {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                val n = gson.fromJson<Notification?>(reader, Notification::class.java) ?: continue
                                try {
                                    batch.add(toDbNotification(n))
                                    if (batch.size >= RESTORE_BATCH_SIZE) {
                                        flushNotificationBatch(batch)
                                    }
                                } catch (e: Exception) {
                                    Log.w(TAG, "Unable to restore notification ${n.id}: ${e.message}. Ignoring.", e)
                                }
                            }
                            reader.endArray()
                            flushNotificationBatch(batch)
                        }
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
            }
        }
    }

    private suspend fun flushNotificationBatch(batch: MutableList<io.heckel.ntfy.db.Notification>) {
        if (batch.isEmpty()) {
            return
        }
        try {
            repository.restoreNotifications(batch)
        } catch (e: Exception) {
            batch.forEach { n ->
                try {
                    repository.restoreNotification(n)
                } catch (rowError: Exception) {
                    Log.w(TAG, "Unable to restore notification ${n.id}: ${rowError.message}. Ignoring.", rowError)
                }
            }
        } finally {
            batch.clear()
        }
    }

    private fun toDbNotification(n: Notification): io.heckel.ntfy.db.Notification {
        val actions = if (n.actions != null) {
            n.actions.map { a ->
                io.heckel.ntfy.db.Action(
                    id = a.id,
                    action = a.action,
                    label = a.label,
                    clear = a.clear,
                    url = a.url,
                    method = a.method,
                    headers = a.headers,
                    body = a.body,
                    intent = a.intent,
                    extras = a.extras,
                    value = a.value,
                    progress = a.progress,
                    error = a.error
                )
            }
        } else {
            null
        }
        val attachment = if (n.attachment != null) {
            io.heckel.ntfy.db.Attachment(
                name = n.attachment.name,
                type = n.attachment.type,
                size = n.attachment.size,
                expires = n.attachment.expires,
                url = n.attachment.url,
                contentUri = n.attachment.contentUri,
                progress = n.attachment.progress,
            )
        } else {
            null
        }
        val icon = if (n.icon != null && !n.icon.url.isNullOrEmpty()) {
            io.heckel.ntfy.db.Icon(
                url = n.icon.url,
                contentUri = n.icon.contentUri,
            )
        } else {
            null
        }
        return io.heckel.ntfy.db.Notification(
            id = n.id,
            subscriptionId = n.subscriptionId,
            timestamp = n.timestamp,
            sequenceId = n.sequenceId ?: n.id,
            title = n.title,
            message = n.message,
            contentType = n.contentType,
            encoding = n.encoding,
            notificationId = 0,
            priority = n.priority,
            tags = n.tags,
            click = n.click,
            icon = icon,
            actions = actions,
            attachment = attachment,
            deleted = n.deleted
        )
    }

    private suspend fun applyUsers(users: List<User>?) {
        if (users == null) {
            return
        }
        users.forEach { u ->
            try {
                repository.addUser(io.heckel.ntfy.db.User(
                    baseUrl = u.baseUrl,
                    username = u.username,
                    password = u.password
                ))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restore user ${u.baseUrl} / ${u.username}: ${e.message}. Ignoring.", e)
            }
        }
    }

    private suspend fun applyTrustedCertificates(certificates: List<TrustedCertificateBackup>?) {
        if (certificates == null) {
            return
        }
        certificates.forEach { c ->
            try {
                CertUtil.parsePemCertificate(c.pem) // Validate the certificate
                repository.addTrustedCertificate(c.baseUrl, c.pem)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restore trusted certificate for ${c.baseUrl}: ${e.message}. Ignoring.", e)
            }
        }
    }

    private suspend fun applyClientCertificates(certificates: List<ClientCertificateBackup>?) {
        if (certificates == null) {
            return
        }
        certificates.forEach { c ->
            try {
                repository.addClientCertificate(c.baseUrl, c.p12Base64, c.password)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restore client certificate for ${c.baseUrl}: ${e.message}. Ignoring.", e)
            }
        }
    }

    private suspend fun createBackupFile(withSettings: Boolean, withSubscriptions: Boolean, withUsers: Boolean): BackupFile {
        return BackupFile(
            magic = FILE_MAGIC,
            version = FILE_VERSION,
            settings = if (withSettings) createSettings() else null,
            subscriptions = if (withSubscriptions) createSubscriptionList() else null,
            notifications = null, // Written directly to the JSON stream
            users = if (withUsers) createUserList() else null,
            trustedCertificates = if (withSettings) createTrustedCertificateList() else null,
            clientCertificates = if (withSettings) createClientCertificateList() else null
        )
    }

    private fun createSettings(): Settings {
        return Settings(
            minPriority = repository.getMinPriority(),
            autoDownloadMaxSize = repository.getAutoDownloadMaxSize(),
            autoDeleteSeconds = repository.getAutoDeleteSeconds(),
            darkMode = repository.getDarkMode(),
            dynamicColors = repository.getDynamicColorsEnabled(),
            connectionProtocol = repository.getConnectionProtocol(),
            broadcastEnabled = repository.getBroadcastEnabled(),
            recordLogs = repository.getRecordLogs(),
            defaultBaseUrl = repository.getDefaultBaseUrl() ?: "",
            mutedUntil = repository.getGlobalMutedUntil(),
            connectionAlertSeconds = repository.getConnectionAlertSeconds(),
            lastSharedTopics = repository.getLastShareTopics()
        )
    }

    private suspend fun createSubscriptionList(): List<Subscription> {
        return repository.getSubscriptions().map { s ->
            Subscription(
                id = s.id,
                baseUrl = s.baseUrl,
                topic = s.topic,
                instant = s.instant,
                dedicatedChannels = s.dedicatedChannels,
                mutedUntil = s.mutedUntil,
                minPriority = s.minPriority,
                autoDelete = s.autoDelete,
                insistent = s.insistent,
                lastNotificationId = s.lastNotificationId,
                icon = s.icon,
                upAppId = s.upAppId,
                upConnectorToken = s.upConnectorToken,
                displayName = s.displayName
            )
        }
    }

    private fun toBackupNotification(n: io.heckel.ntfy.db.Notification): Notification = run {
            val actions = n.actions?.map { a ->
                Action(
                    id = a.id,
                    action = a.action,
                    label = a.label,
                    clear = a.clear,
                    url = a.url,
                    method = a.method,
                    headers = a.headers,
                    body = a.body,
                    intent = a.intent,
                    extras = a.extras,
                    value = a.value,
                    progress = a.progress,
                    error = a.error
                )
            }
            val attachment = if (n.attachment != null) {
                Attachment(
                    name = n.attachment.name,
                    type = n.attachment.type,
                    size = n.attachment.size,
                    expires = n.attachment.expires,
                    url = n.attachment.url,
                    contentUri = n.attachment.contentUri,
                    progress = n.attachment.progress,
                )
            } else {
                null
            }
            val icon = if (n.icon != null && n.icon.hasValidUrl()) {
                Icon(
                    url = n.icon.url,
                    contentUri = n.icon.contentUri,
                )
            } else {
                null
            }
            Notification(
                id = n.id,
                subscriptionId = n.subscriptionId,
                timestamp = n.timestamp,
                sequenceId = n.sequenceId,
                title = n.title,
                message = n.message,
                contentType = n.contentType,
                encoding = n.encoding,
                priority = n.priority,
                tags = n.tags,
                click = n.click,
                icon = icon,
                actions = actions,
                attachment = attachment,
                deleted = n.deleted
            )
    }

    private suspend fun createUserList(): List<User> {
        return repository.getUsers().map { u ->
            User(
                baseUrl = u.baseUrl,
                username = u.username,
                password = u.password
            )
        }
    }

    private suspend fun createTrustedCertificateList(): List<TrustedCertificateBackup> {
        return repository.getTrustedCertificates().map { trustedCert ->
            TrustedCertificateBackup(
                baseUrl = trustedCert.baseUrl,
                pem = trustedCert.pem
            )
        }
    }

    private suspend fun createClientCertificateList(): List<ClientCertificateBackup> {
        return repository.getClientCertificates().map { clientCert ->
            ClientCertificateBackup(
                baseUrl = clientCert.baseUrl,
                p12Base64 = clientCert.p12Base64,
                password = clientCert.password
            )
        }
    }

    companion object {
        private const val FILE_MAGIC = "ntfy2586"
        private const val FILE_VERSION = 1
        private const val RESTORE_BATCH_SIZE = 256
        private const val TAG = "NtfyExporter"
    }
}

data class BackupFile(
    val magic: String,
    val version: Int,
    val settings: Settings?,
    val subscriptions: List<Subscription>?,
    val notifications: List<Notification>?,
    val users: List<User>?,
    val trustedCertificates: List<TrustedCertificateBackup>? = null,
    val clientCertificates: List<ClientCertificateBackup>? = null
)

data class Settings(
    val minPriority: Int?,
    val autoDownloadMaxSize: Long?,
    val autoDeleteSeconds: Long?,
    val darkMode: Int?,
    val dynamicColors: Boolean?,
    val connectionProtocol: String?,
    val broadcastEnabled: Boolean?,
    val recordLogs: Boolean?,
    val defaultBaseUrl: String?,
    val mutedUntil: Long?,
    val connectionAlertSeconds: Long?,
    val lastSharedTopics: List<String>?,
)

data class Subscription(
    val id: Long,
    val baseUrl: String,
    val topic: String,
    val instant: Boolean,
    val dedicatedChannels: Boolean,
    val mutedUntil: Long,
    val minPriority: Int?,
    val autoDelete: Long?,
    val insistent: Int?,
    val lastNotificationId: String?,
    val icon: String?,
    val upAppId: String?,
    val upConnectorToken: String?,
    val displayName: String?
)

data class Notification(
    val id: String,
    val subscriptionId: Long,
    val timestamp: Long,
    @SerializedName("sequence_id") val sequenceId: String?, // Sequence ID for updating notifications
    val title: String,
    val message: String,
    val contentType: String, // "" or "text/markdown" (empty assumes "text/plain")
    val encoding: String, // "base64" or ""
    val priority: Int, // 1=min, 3=default, 5=max
    val tags: String,
    val click: String, // URL/intent to open on notification click
    val icon: Icon?,
    val actions: List<Action>?,
    val attachment: Attachment?,
    val deleted: Boolean
)

data class Action(
    val id: String, // Synthetic ID to identify result, and easily pass via Broadcast and WorkManager
    val action: String, // "view", "http", "broadcast", or "copy"
    val label: String,
    val clear: Boolean?, // clear notification after successful execution
    val url: String?, // used in "view" and "http" actions
    val method: String?, // used in "http" action
    val headers: Map<String,String>?, // used in "http" action
    val body: String?, // used in "http" action
    val intent: String?, // used in "broadcast" action
    val extras: Map<String,String>?, // used in "broadcast" action
    val value: String? = null, // used in "copy" action
    val progress: Int?, // used to indicate progress in popup
    val error: String? // used to indicate errors in popup
)

data class Attachment(
    val name: String, // Filename
    val type: String?, // MIME type
    val size: Long?, // Size in bytes
    val expires: Long?, // Unix timestamp
    val url: String, // URL (mandatory, see ntfy server)
    val contentUri: String?, // After it's downloaded, the content:// location
    val progress: Int, // Progress during download, -1 if not downloaded
)

data class Icon(
    val url: String?, // URL (nullable to handle corrupt backup files)
    val contentUri: String?, // After it's downloaded, the content:// location
)

data class User(
    val baseUrl: String,
    val username: String,
    val password: String
)

data class TrustedCertificateBackup(
    val baseUrl: String,
    val pem: String
)

data class ClientCertificateBackup(
    val baseUrl: String,
    val p12Base64: String,
    val password: String
)

class InvalidBackupFileException : Exception("Invalid backup file format")
