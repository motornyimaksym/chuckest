package dev.chuckest.benchmark
import android.content.Context
import okhttp3.OkHttpClient
object Profile {
    fun create(context: Context): ClientHandle = ClientHandle(OkHttpClient(), {})
}
