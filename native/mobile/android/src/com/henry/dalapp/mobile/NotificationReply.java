package com.henry.dalapp.mobile;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.json.JSONException;
import org.json.JSONObject;

/** Not exported. Only RemoteInput text crosses back from SystemUI, never a caller-supplied
 * home, assistant, protocol envelope, intent to approve, or authorization to open the home. */
public final class NotificationReply extends BroadcastReceiver {
    private static final String SEND = "com.henry.dalapp.mobile.REPLY";
    private static final String TOKEN = SEND + ".token";
    private static final String INPUT = SEND + ".text";
    private static final String SCHEME = "dalapp-mobile-reply";

    // Owned exclusively by the application worker. No surviving process means no ticket.
    static final class Card {
        final JSONObject notice;
        final String token = UUID.randomUUID().toString();
        final PendingIntent sender;

        Card(Context context, JSONObject notice, Notification.Builder builder) throws JSONException {
            this.notice = notice;
            String name = notice.getJSONObject("kind").getJSONObject("Answer").getString("name");
            Intent intent = new Intent(context, NotificationReply.class).setPackage(context.getPackageName())
                    .setAction(SEND).setData(Uri.fromParts(SCHEME, token, null));
            int mutable = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            sender = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT | mutable);
            CharSequence label = context.getText(R.string.mobile_reply);
            Notification.Action.Builder action = new Notification.Action.Builder(null, label, sender)
                    .addRemoteInput(new RemoteInput.Builder(INPUT).setLabel(label).build())
                    .setAllowGeneratedReplies(false);
            if (Build.VERSION.SDK_INT >= 28) action.setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY);
            if (Build.VERSION.SDK_INT >= 31) action.setAuthenticationRequired(true);
            Bundle extra = new Bundle();
            extra.putString(TOKEN, token);
            builder.addExtras(extra).setContentTitle(context.getString(R.string.mobile_answer_title, name))
                    .addAction(action.build());
        }
    }

    static boolean unlocked(Context context) {
        KeyguardManager lock = context.getSystemService(KeyguardManager.class);
        return !lock.isKeyguardLocked() && !lock.isDeviceLocked();
    }

    static boolean active(Context context, String token) {
        return MobileWakeJob.active(context, TOKEN, token);
    }

    @Override public void onReceive(Context context, Intent intent) {
        Uri uri = intent.getData();
        if (!SEND.equals(intent.getAction()) || uri == null || !SCHEME.equals(uri.getScheme())) return;
        String token = uri.getSchemeSpecificPart();
        if (token == null || token.length() != 36) return;
        Bundle input = RemoteInput.getResultsFromIntent(intent);
        CharSequence value = input == null ? null : input.getCharSequence(INPUT);
        String text = value == null || value.length() > 65536 ? null : value.toString();
        MobileApplication app = (MobileApplication) context.getApplicationContext();
        PendingResult result = goAsync();
        // Expiry revokes queued work. The broadcast timeout is NOT proof about
        // an admission already in progress and never authorizes a retry.
        long until = SystemClock.elapsedRealtime() + 7000;
        Handler main = new Handler(Looper.getMainLooper());
        AtomicBoolean finished = new AtomicBoolean();
        Runnable finish = () -> { if (finished.compareAndSet(false, true)) result.finish(); };
        main.postDelayed(finish, 8000);
        app.reply(token, text, until).whenComplete((ignored, error) -> {
            if (error != null) Log.w("DalappMobile", "reply_failed:" + error.getClass().getSimpleName());
            main.removeCallbacks(finish);
            finish.run();
        });
    }
}
