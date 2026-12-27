package io.heckel.ntfy.firebase

/** The path a message first arrived on, counted for the device registration (see DeviceRegistrar.messagesReceived). */
enum class ReceivedVia {
    TOPIC, // FCM topic message
    DEVICE, // FCM message to this device's FID
    STREAM, // Instant delivery (WebSocket or JSON stream)
    POLL // Poll, i.e. missed by push
}
