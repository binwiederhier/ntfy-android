package io.heckel.ntfy.firebase

import android.util.AtomicFile
import androidx.core.util.readText
import androidx.core.util.writeText
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import io.heckel.ntfy.util.Log
import java.io.File

/**
 * Loads and saves the DeviceState as JSON. The app keeps the file in noBackupFilesDir: a backup restored
 * to another phone must not reuse this device's id (the server would move the row to the other phone's FID).
 */
class DeviceStateStore(file: File) {
    private val file = AtomicFile(file)
    private val gson = Gson()

    fun load(): DeviceState {
        if (!file.baseFile.exists()) {
            return DeviceState()
        }
        val json = try {
            gson.fromJson(file.readText(), StateJson::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read device state, starting over: ${e.message}")
            null
        } ?: return DeviceState()
        return DeviceState(
            id = json.id,
            fid = json.fid,
            fingerprint = json.fingerprint,
            received = json.received ?: emptyList(),
            delivery = Delivery.parse(json.delivery),
            needsUnsubscribe = json.needsUnsubscribe ?: false,
            lastRegisteredAt = json.lastRegisteredAt,
            resubscribedAt = json.resubscribedAt
        )
    }

    fun save(state: DeviceState) {
        try {
            file.writeText(gson.toJson(state)) // AtomicFile: a crash mid-write never leaves a half-written file behind
        } catch (e: Exception) {
            Log.w(TAG, "Cannot write device state: ${e.message}")
        }
    }

    // Gson ignores Kotlin defaults and nullability, so the file is decoded into nullable fields first. Saved from
    // DeviceState directly, under the same names.
    private data class StateJson(
        @SerializedName("id") val id: String?,
        @SerializedName("fid") val fid: String?,
        @SerializedName("fingerprint") val fingerprint: String?,
        @SerializedName("received") val received: List<ReceivedHour>?,
        @SerializedName("delivery") val delivery: String?,
        @SerializedName("needs_unsubscribe") val needsUnsubscribe: Boolean?,
        @SerializedName("last_registered_at") val lastRegisteredAt: Long?,
        @SerializedName("resubscribed_at") val resubscribedAt: Long?
    )

    companion object {
        private const val TAG = "NtfyDeviceStateStore"
    }
}
