package io.heckel.ntfy.backup

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.firebase.DeviceRegistrar
import io.heckel.ntfy.msg.NotificationService
import io.heckel.ntfy.util.CertUtil
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.topicUrl
import java.io.InputStreamReader
import java.io.OutputStreamWriter

class Backuper(val context: Context) {
    private val gson = Gson()
    private val resolver = context.applicationContext.contentResolver
    private val repository = (context.applicationContext as Application).repository
    private val registrar = DeviceRegistrar.getInstance(context)
    private val notifier = NotificationService(context)

    suspend fun backup(uri: Uri, withSettings: Boolean = true, withSubscriptions: Boolean = true, withUsers: Boolean = true) {
        Log.d(TAG, "Backing up settings to file $uri")
        val backupFile = createBackupFile(withSettings, withSubscriptions, withUsers)
        val outputStream = resolver.openOutputStream(uri) ?: throw Exception("Cannot open output stream")
        // Write straight to the file: holding the whole JSON string and its bytes ran out of memory with many notifications
        OutputStreamWriter(outputStream, Charsets.UTF_8).buffered().use { gson.toJson(backupFile, it) }
        Log.d(TAG, "Backup done")
    }

    suspend fun restore(uri: Uri) {
        Log.d(TAG, "Restoring settings from file $uri")
        val reader = JsonReader(InputStreamReader(resolver.openInputStream(uri)))
        val backupFile = gson.fromJson<BackupFile>(reader, BackupFile::class.java)
        applyBackupFile(backupFile)
        Log.d(TAG, "Restoring done")
    }

    fun settingsAsString(): String {
        val gson = GsonBuilder().setPrettyPrinting().create()
        return gson.toJson(createSettings())
    }

    private suspend fun applyBackupFile(backupFile: BackupFile) {
        if (backupFile.magic != FILE_MAGIC) {
            throw InvalidBackupFileException()
        }
        applySettings(backupFile.settings)
        val groupIdMapping = applyGroups(backupFile.groups)
        applySubscriptions(backupFile.subscriptions, groupIdMapping)
        applyNotifications(backupFile.notifications)
        applyUsers(backupFile.users)
        applyTrustedCertificates(backupFile.trustedCertificates)
        applyClientCertificates(backupFile.clientCertificates)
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

    private suspend fun applyGroups(groups: List<Group>?): Map<Long, Long> {
        if (groups.isNullOrEmpty()) {
            return emptyMap()
        }
        // Group IDs are auto-generated, so remember the mapping from backup ID to new ID. This
        // allows subscriptions to be assigned to the restored groups.
        val idMapping = mutableMapOf<Long, Long>()
        // Restoring a backup into an existing install must not duplicate groups that are already
        // there. Match by name (case-insensitively) and reuse the existing group instead.
        val existingGroupIds = repository.getGroups()
            .associate { it.name.trim().lowercase() to it.id }
            .toMutableMap()
        groups.sortedBy { it.sortOrder }.forEach { group ->
            val name = group.name.trim()
            if (name.isEmpty()) {
                return@forEach
            }
            val newId = existingGroupIds[name.lowercase()] ?: repository.addGroup(name).also {
                existingGroupIds[name.lowercase()] = it
            }
            idMapping[group.id] = newId
        }
        return idMapping
    }

    private suspend fun applySubscriptions(subscriptions: List<Subscription>?, groupIdMapping: Map<Long, Long>) {
        if (subscriptions == null) {
            return
        }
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
                    groupId = s.groupId?.let { groupIdMapping[it] },
                )
                repository.addSubscription(subscription)

                // Subscribe to Firebase topics (only while on FCM topic delivery)
                registrar.maybeSubscribe(subscription)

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

    private suspend fun applyNotifications(notifications: List<Notification>?) {
        if (notifications == null) {
            return
        }
        notifications.forEach { n ->
            try {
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
                repository.addNotification(io.heckel.ntfy.db.Notification(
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
                ))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restore notification ${n.id}: ${e.message}. Ignoring.", e)
            }
        }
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
            groups = if (withSubscriptions) createGroupList() else null,
            notifications = if (withSubscriptions) createNotificationList() else null,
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
                displayName = s.displayName,
                groupId = s.groupId
            )
        }
    }

    private suspend fun createNotificationList(): List<Notification> {
        return repository.getNotifications().map { n ->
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

    private suspend fun createGroupList(): List<Group> {
        return repository.getGroups().map { group ->
            Group(
                id = group.id,
                name = group.name,
                sortOrder = group.sortOrder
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
        private const val FILE_VERSION = 2
        private const val TAG = "NtfyExporter"
    }
}

data class BackupFile(
    val magic: String,
    val version: Int,
    val settings: Settings?,
    val subscriptions: List<Subscription>?,
    val groups: List<Group>? = null,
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
    val displayName: String?,
    val groupId: Long? = null // Added in backup format v2
)

data class Group(
    val id: Long,
    val name: String,
    val sortOrder: Int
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
