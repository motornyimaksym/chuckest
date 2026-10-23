package dev.chuckest.sample;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import dev.chuckest.api.BodyDecoder;
import dev.chuckest.api.Chuckest;
import dev.chuckest.api.ChuckestCollector;
import dev.chuckest.api.ChuckestInterceptor;
import dev.chuckest.api.ContentEncodingDecoder;
import dev.chuckest.api.ExportFormat;
import dev.chuckest.api.RetentionManager;

import java.io.InputStream;
import java.util.Arrays;

import okhttp3.Request;
import okhttp3.Response;
import okio.ByteString;

/**
 * Compile-time usage fixture for a Java consumer (F062).
 *
 * Pins the public Chuckest API surface for Java: names, overloads, parameter
 * and return types. This class must compile unchanged against both the full
 * and the no-op artifact (sample debug vs release variants). It is not
 * executed at runtime.
 */
public final class JavaApiUsage {
    private JavaApiUsage() {
    }

    public static ChuckestInterceptor buildInterceptor(Context context, ChuckestCollector collector) {
        return new ChuckestInterceptor.Builder(context)
                .collector(collector)
                .maxContentLength(ChuckestInterceptor.DEFAULT_MAX_CONTENT_LENGTH)
                .redactHeaders(Arrays.asList("X-Api-Key", "Authorization"))
                .alwaysReadResponseBody(false)
                .addBodyDecoder(new BodyDecoder() {
                    @Override
                    public String decodeRequest(Request request, ByteString body) {
                        return null;
                    }

                    @Override
                    public String decodeResponse(Response response, ByteString body) {
                        return null;
                    }
                })
                .addContentEncodingDecoder(new ContentEncodingDecoder() {
                    @Override
                    public String getEncoding() {
                        return "identity";
                    }

                    @Override
                    public InputStream decode(InputStream capturedInput) {
                        return capturedInput;
                    }
                })
                .skipPaths("/health", "/metrics")
                .skipPaths(new kotlin.text.Regex("/assets/.*"))
                .skipDomains("example.invalid")
                .skipDomains(new kotlin.text.Regex(".*\\.internal\\.invalid"))
                .createShortcut(true)
                .build();
    }

    public static void exercise(Context context) {
        ChuckestInterceptor interceptor = buildInterceptor(context, new ChuckestCollector(context));
        interceptor.redactHeader("X-Trace-Id");
        ChuckestCollector collector = new ChuckestCollector(
                context, true, RetentionManager.Period.ONE_HOUR);
        collector.setShowNotification(false);
        RetentionManager manager = new RetentionManager(context, RetentionManager.Period.FOREVER);
        String extension = manager.getPeriod().name() + ":" + ExportFormat.LOG.getExtension();
        Uri export = collector.writeTransactions(context, null, ExportFormat.HAR);
        Intent launch = Chuckest.getLaunchIntent(context);
        Chuckest.dismissNotifications(context);
        boolean noOp = !Chuckest.INSTANCE.isOp();
        Object never = new Object[]{interceptor, collector, manager, extension, export, launch, noOp};
    }
}
