package app.revanced.extension.maps;

import android.util.Log;
import android.view.View;

/**
 * Hides cosmetic Google Maps UI chrome to give the map more space.
 *
 * <p>Each helper is injected by a bytecode patch right after the target view is
 * obtained (via {@code findViewById}). The patch passes the view here, and this
 * class collapses it to {@link View#GONE}. All work is fail-safe: a null view or
 * any exception is swallowed so the host UI is never destabilised.
 *
 * <p>The hide is idempotent and only acts (and logs) when the view is not already
 * {@code GONE}, so it is safe to call from frequently-invoked accessors without
 * spamming the log.
 */
public final class MapUiHider {
    private static final String TAG = "RevancedMaps";

    /** Flip to true to log each hide for on-device verification. */
    private static final boolean DEBUG = true;

    private MapUiHider() {
    }

    /**
     * Hides the bottom navigation bar ("Explore" / "You" / "Contribute"), but only
     * the main bar: it is identified by its resource-id entry name {@code bottom_nav}
     * (stable across releases, unlike the numeric id), so other
     * {@code BottomNavigationView}s elsewhere in the app are left alone.
     */
    public static void hideBottomNav(View view) {
        try {
            if (view == null || !"bottom_nav".equals(resourceEntryName(view))) {
                return;
            }
        } catch (Throwable t) {
            return;
        }
        hide(view, "bottom-nav");
    }

    /** The view's resource-id entry name (e.g. "bottom_nav"), or null if unavailable. */
    private static String resourceEntryName(View view) {
        try {
            int id = view.getId();
            if (id == View.NO_ID) {
                return null;
            }
            return view.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Diagnostic: logs that the Hotels ad-slot eligibility gate (ataa.e) was hit. */
    public static void hotelsEligibilityChecked() {
        Log.i(TAG, "HotelsAd ataa.e() called -> forcing false");
    }

    /** Diagnostic: logs that the Hotels ad-slot view accessor (ataa.c) was hit. */
    public static void hotelsViewRequested() {
        Log.i(TAG, "HotelsAd ataa.c() called -> forcing null");
    }

    private static void hide(View view, String what) {
        try {
            if (view == null || view.getVisibility() == View.GONE) {
                return;
            }
            view.setVisibility(View.GONE);
            if (DEBUG) {
                Log.i(TAG, "MapUiHider hid " + what + " (" + view.getClass().getSimpleName() + ")");
            }
        } catch (Throwable t) {
            Log.i(TAG, "MapUiHider failed for " + what + ": " + t);
        }
    }
}
