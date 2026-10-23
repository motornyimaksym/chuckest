package dev.chuckest.sample

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Entry screen for the core, Brotli, and release no-op sample variants. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            setText(R.string.chuckest_sample_status)
            textSize = 18f
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        })
    }
}
