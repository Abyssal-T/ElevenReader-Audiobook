package app.morphe.extension.shared;

import android.app.Activity;
import android.content.Context;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal shared runtime surface required by the ElevenReader exporter.
 * This class is packaged into extensions/shared.mpe and injected by
 * Morphe's sharedExtensionPatch before the app-specific extension is loaded.
 */
public final class Utils {
    private static volatile Context context;
    private static volatile WeakReference<Activity> activityRef = new WeakReference<>(null);

    private static final ExecutorService BACKGROUND = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "ElevenReader-Export");
        thread.setDaemon(true);
        return thread;
    });

    private Utils() {}

    /** Called by Morphe's generated Activity onCreate hook. */
    public static void setContext(Context appContext) {
        if (appContext == null) return;
        context = appContext.getApplicationContext() != null
                ? appContext.getApplicationContext()
                : appContext;
        if (appContext instanceof Activity) {
            activityRef = new WeakReference<>((Activity) appContext);
        }
    }

    public static Context getContext() {
        return context;
    }

    public static Activity getActivity() {
        Activity activity = activityRef.get();
        if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            return activity;
        }
        return null;
    }

    public static void setActivity(Activity activity) {
        activityRef = new WeakReference<>(activity);
    }

    public static void runOnBackgroundThread(Runnable task) {
        if (task != null) BACKGROUND.execute(task);
    }
}
