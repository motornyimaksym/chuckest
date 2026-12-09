package dev.chuckest.sample

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.chuckest.api.Chuckest
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class MainActivity : Activity() {
    private val client by lazy {
        OkHttpClient.Builder()
            .addInterceptor(
                ChuckestInterceptor.Builder(applicationContext)
                    .collector(ChuckestCollector(applicationContext, showNotification = false))
                    .redactHeaders("Authorization")
                    .build(),
            )
            // Return synthetic responses after Chuckest sees the request.
            .addInterceptor { chain ->
                val request = chain.request()
                val json = "application/json".toMediaType()
                val (code, message, body) = when (request.url.encodedPath) {
                    "/v1/orders" -> Triple(
                        200,
                        "OK",
                        """{"orders":[{"id":"DEMO-101","status":"shipped"},{"id":"DEMO-102","status":"shipped"}]}""",
                    )
                    "/v1/orders/DEMO-999" -> Triple(404, "Not Found", """{"error":"Order not found"}""")
                    else -> Triple(503, "Service Unavailable", """{"error":"Try again later"}""")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(message)
                    .header("Cache-Control", "no-store")
                    .header("Content-Type", json.toString())
                    .body(body.toResponseBody(json))
                    .build()
            }
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply {
                setText(if (Chuckest.isOp) R.string.chuckest_sample_status else R.string.chuckest_sample_noop)
                textSize = 18f
            })
            addView(Button(context).apply {
                setText(R.string.chuckest_sample_run)
                setOnClickListener {
                    isEnabled = false
                    Thread {
                        for (path in listOf("/v1/orders", "/v1/orders/DEMO-999", "/v1/availability")) {
                            val request = Request.Builder()
                                .url("http://demo.invalid$path")
                                .header("Authorization", "Bearer demo-placeholder")
                                .build()
                            client.newCall(request).execute().use { it.body?.string() }
                        }
                        runOnUiThread { isEnabled = true }
                    }.start()
                }
            })
            addView(Button(context).apply {
                setText(R.string.chuckest_sample_open)
                isEnabled = Chuckest.isOp
                setOnClickListener { startActivity(Chuckest.getLaunchIntent(this@MainActivity)) }
            })
        })
    }
}
