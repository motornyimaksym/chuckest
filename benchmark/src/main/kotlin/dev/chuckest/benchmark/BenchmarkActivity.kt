package dev.chuckest.benchmark

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Identical startup surface in every matched release profile. */
class BenchmarkActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply { text = "Chuckest benchmark" })
    }
}
