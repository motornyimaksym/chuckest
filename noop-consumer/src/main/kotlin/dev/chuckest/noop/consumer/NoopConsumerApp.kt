package dev.chuckest.noop.consumer

import android.app.Application

/**
 * Minimal application class for the release-only no-op consumer: keeps the
 * minimal dex code needed for R8 to produce a valid installable APK while the
 * inspector artifacts stay stripped. Holds no inspector state.
 */
class NoopConsumerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Reference stdlib so R8 keeps it (consumer is a Kotlin app).
        listOf(1, 2, 3).size
    }
}
