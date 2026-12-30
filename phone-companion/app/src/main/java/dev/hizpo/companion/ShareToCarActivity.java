package dev.hizpo.companion;

import android.app.Activity;
import android.content.Intent;
import android.net.Network;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/**
 * Translucent share-sheet & {@code geo:} trampoline activity ("Send to Hizpo Car").
 * Resolves {@code maps.app.goo.gl} / {@code goo.gl/maps} shortlinks off the main thread over
 * cellular/validated internet, enqueues the destination into {@link DestinationQueue}, shows a
 * brief confirmation {@link Toast}, and finishes immediately.
 */
public final class ShareToCarActivity extends Activity {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final OkHttpClient SHORTLINK_HTTP = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }

        final String action = intent.getAction();
        final String sharedText;
        final String subject;
        if (Intent.ACTION_SEND.equals(action)) {
            sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
            subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        } else if (Intent.ACTION_VIEW.equals(action)) {
            sharedText = intent.getDataString();
            subject = null;
        } else {
            finish();
            return;
        }

        if ((sharedText == null || sharedText.trim().isEmpty())
                && (subject == null || subject.trim().isEmpty())) {
            finish();
            return;
        }

        final android.content.Context appCtx = getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());

        WORKER.execute(() -> {
            String effectiveText = sharedText != null ? sharedText : "";
            String url = DestinationQueue.extractFirstUrl(effectiveText);
            if (url != null && DestinationQueue.isShortMapsUrl(url)) {
                PhoneTelemetry telemetry = new PhoneTelemetry(appCtx, null, new Prefs(appCtx));
                Network net = telemetry.findInternetNetwork();
                OkHttpClient client = HeadUnitProxyServer.buildInternetClient(SHORTLINK_HTTP, net);
                String resolved = DestinationQueue.resolveShortlink(client, url);
                if (resolved != null && !resolved.equals(url)) {
                    effectiveText = effectiveText.replace(url, resolved);
                }
            }

            DestinationQueue queue = new DestinationQueue(appCtx);
            DestinationQueue.Destination dest = DestinationQueue.parseSharedText(effectiveText, subject);
            queue.enqueue(dest);

            final String label = (dest.name != null && !dest.name.isEmpty())
                    ? dest.name
                    : dest.query;
            mainHandler.post(() -> {
                Toast.makeText(appCtx, "Sent to Hizpo Car: " + label, Toast.LENGTH_SHORT).show();
                finish();
            });
        });
    }
}
