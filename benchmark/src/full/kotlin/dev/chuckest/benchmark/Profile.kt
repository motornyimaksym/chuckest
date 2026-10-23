package dev.chuckest.benchmark
import android.content.Context
import dev.chuckest.api.ChuckestCollector
import dev.chuckest.api.ChuckestInterceptor
import dev.chuckest.api.RetentionManager
import okhttp3.OkHttpClient
object Profile {
    fun create(context: Context): ClientHandle {
        val collector = ChuckestCollector(context, false, RetentionManager.Period.ONE_HOUR)
        val interceptor = ChuckestInterceptor.Builder(context).collector(collector).createShortcut(false)
            .addContentEncodingDecoder(dev.chuckest.brotli.BrotliDecoder()).build()
        return ClientHandle(OkHttpClient.Builder().addNetworkInterceptor(interceptor).build(), { collector.close() })
    }
}
