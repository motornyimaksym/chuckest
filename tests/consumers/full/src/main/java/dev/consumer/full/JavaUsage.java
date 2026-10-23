package dev.consumer.full;

import android.content.Context;
import dev.chuckest.api.Chuckest;
import dev.chuckest.api.ChuckestCollector;
import dev.chuckest.api.ChuckestInterceptor;
import dev.chuckest.api.ExportFormat;
import dev.chuckest.brotli.BrotliDecoder;
import okhttp3.OkHttpClient;

/**
 * Java consumer usage of the published FULL artifacts: the same facade called
 * from Java, with the optional decoder registered explicitly. Compiled against
 * the local repository only.
 */
public final class JavaUsage {
    private JavaUsage() {}

    public static OkHttpClient client(Context context) {
        ChuckestCollector collector = new ChuckestCollector(context);
        ChuckestInterceptor interceptor = new ChuckestInterceptor.Builder(context)
                .collector(collector)
                .addContentEncodingDecoder(new BrotliDecoder())
                .build();
        return new OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .build();
    }

    public static boolean isInspectorActive() {
        return Chuckest.INSTANCE.isOp();
    }

    public static ExportFormat logFormat() {
        return ExportFormat.LOG;
    }
}
