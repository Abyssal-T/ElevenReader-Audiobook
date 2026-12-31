package app.elevenreader.extension;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Handles the explicit Cancel action on the user-initiated export notification. */
public final class PlaybackExportCancelReceiver extends BroadcastReceiver {
    public static final String ACTION_CANCEL =
            "app.elevenreader.extension.action.CANCEL_EXPORT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_CANCEL.equals(intent.getAction())) return;
        OfflineAudioExportBridge.cancelExportFromNotification(context);
    }
}
