package app.elevenreader.extension;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.util.Log;

/**
 * WorkManager lives in the injected extension DEX, while the target APK keeps its
 * own resource table. Its optional test-mode boolean can therefore resolve to a
 * host string resource with the same numeric ID. WorkManager only uses this flag
 * to enable test scheduling behavior; false is the production default.
 */
public final class WorkManagerResourceContext extends ContextWrapper {
    private static final String TAG = "ElevenReaderExport";
    private final Resources safeResources;

    public WorkManagerResourceContext(Context base) {
        super(base);
        final Resources hostResources = base.getResources();
        safeResources = new Resources(
                hostResources.getAssets(),
                hostResources.getDisplayMetrics(),
                hostResources.getConfiguration()
        ) {
            @Override
            public boolean getBoolean(int id) throws NotFoundException {
                try {
                    return super.getBoolean(id);
                } catch (NotFoundException missing) {
                    String resourceType = null;
                    try {
                        resourceType = hostResources.getResourceTypeName(id);
                    } catch (NotFoundException ignored) {
                        // The extension resource ID may not exist in the host table.
                    }
                    if (resourceType == null || !"bool".equals(resourceType)) {
                        Log.w(TAG, "Using WorkManager production default for an unmapped boolean resource id=0x"
                                + Integer.toHexString(id));
                        return false;
                    }
                    throw missing;
                }
            }
        };
    }

    @Override
    public Context getApplicationContext() {
        // WorkManager normalizes its input to the application context during init.
        // Return this wrapper so its resource compatibility behavior is retained.
        return this;
    }

    @Override
    public Resources getResources() {
        return safeResources;
    }
}
