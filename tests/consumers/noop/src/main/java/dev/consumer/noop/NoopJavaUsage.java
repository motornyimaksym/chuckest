package dev.consumer.noop;

import android.content.Context;
import dev.chuckest.api.Chuckest;
import dev.chuckest.api.ChuckestCollector;
import dev.chuckest.api.ChuckestInterceptor;
import dev.chuckest.api.ExportFormat;
import okhttp3.OkHttpClient;

/**
 * Java consumer usage of the published NOOP artifact: the same facade called
 * from Java. Compiled against the local repository only.
 */
public final class NoopJavaUsage {
    private NoopJavaUsage() {}

    public static OkHttpClient client(Context context) {
        ChuckestCollector collector = new ChuckestCollector(context);
        ChuckestInterceptor interceptor = new ChuckestInterceptor.Builder(context)
                .collector(collector)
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
