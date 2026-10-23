package dev.chuckest.baseline

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import okhttp3.OkHttpClient

class MainActivity : Activity() {
    private val client = OkHttpClient()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "OkHttp baseline — no inspector. Timeout: " + client.callTimeoutMillis
        })
    }
}
