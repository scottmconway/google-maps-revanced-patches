package app.revanced.extension.maps;

import android.util.Log;

/**
 * Removes sponsored result cards from the Google Maps search-results list.
 *
 * <p>The result cards are server-driven YouTube-Elements ({@code aiwy} view-models).
 * Their content is an opaque serialized protobuf, but a card is sponsored iff that
 * serialized Element renders the ad template ({@code place_tile_ad}) / carries the
 * {@code XGMMPlaceTileAds} flag and ad-click tracking tokens; organic cards render
 * {@code place_tile} and have none. Because the protobuf base class exposes a
 * non-obfuscated {@code toByteArray()}, each card's Element proto is serialized and
 * its bytes scanned for those markers.
 *
 * <p>Wiring (from the bytecode patch): {@link #shouldSkipItem(Object)} is injected
 * at the top of the adapter data-manager's add method ({@code bkxn.g(Lbkvx;)}). When
 * it returns {@code true} the patch issues an early {@code return-void}, so the
 * sponsored item is never added to the backing list. This is a DATA-layer filter:
 * the adapter's item count and all position-based accessors naturally exclude the
 * card, so there is no view manipulation and it is robust to view recycling.
 *
 * <p>Fail-open: any reflection / serialization failure, or a non-result-card model,
 * yields {@code false} so the item is kept. The add method is a global "Curvular"
 * chokepoint, so a cheap model-class gate ({@code aiwy}) short-circuits every
 * non-search list before any proto work.
 */
public final class SponsoredCardFilter {
    private static final String TAG = "RevancedMaps";

    /** Build stamp; logged once so any capture proves the live build. */
    private static final String VERSION = "cardfilter-v18-datalayer";
    private static volatile boolean versionLogged = false;

    /**
     * Master debug switch. When true, every sponsored decision and a periodic
     * blast-radius summary (total add calls, distinct model classes, skip count) are
     * logged. Flip to true to re-verify the discriminator after a Maps update (the
     * obfuscated class names are version-pinned and change between releases).
     */
    private static final boolean DEBUG = false;

    /** Result-card view-model class (search list); only these are inspected. */
    private static final String CARD_MODEL_SIMPLE_NAME = "aiwy";

    /**
     * Strong, ad-only structural markers: their presence alone marks a sponsored
     * card. Confirmed on device: sponsored result cards render the
     * {@code place_tile_ad} template and carry the {@code XGMMPlaceTileAds} flag,
     * while organic cards render {@code place_tile} and have neither.
     *
     * <p>Deliberately NOT used: "Sponsored", "About this ad", "DEAL",
     * "sponsored_action_banner" - those are template-library boilerplate present in
     * EVERY card (organic included), so matching them hides organic results too.
     */
    private static final String[] STRONG_AD_MARKERS = {
        "place_tile_ad", "XGMMPlaceTileAds",
    };

    /**
     * Ad-click / tracking URL tokens. Sponsored cards embed these many times
     * (observed ~13 each); organic cards have zero. Used as a fallback signal,
     * thresholded (>= {@link #AD_CLICK_THRESHOLD} total) so a stray occurrence cannot
     * flag an organic card and so ad detection survives a template-name change.
     */
    private static final String[] AD_CLICK_TOKENS = {
        "aclk", "adurl", "gclid",
    };
    private static final int AD_CLICK_THRESHOLD = 2;

    /**
     * Extra tokens logged (counts only) in DEBUG to confirm the discriminator holds
     * on the user's data: the organic render template and the boilerplate labels
     * that must NOT drive the verdict.
     */
    private static final String[] DEBUG_TOKENS = {
        "place_tile_ad", "place_tile.eml", "XGMMPlaceTileAds", "googleadservices",
        "aclk", "adurl", "gclid", "Sponsored", "About this ad",
    };

    /** Per-class cached no-arg item-model accessor ({@code bkvx.a()}), or NONE. */
    private static final java.util.Map<Class<?>, java.lang.reflect.Method> MODEL_ACCESSOR =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, java.lang.reflect.Method>();

    /** Per-class cached no-arg `toByteArray()` proto serializer (or NONE sentinel). */
    private static final java.util.Map<Class<?>, java.lang.reflect.Method> PROTO_SERIALIZER =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, java.lang.reflect.Method>();

    /** Blast-radius diagnostics (DEBUG): total add calls and confirmed skips. */
    private static final java.util.concurrent.atomic.AtomicLong TOTAL =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong SKIPPED =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Distinct model class simple names seen at the add hook -> count (DEBUG).
     * Typed as ConcurrentHashMap (not Map) so {@code putIfAbsent} binds to the
     * ConcurrentMap override (API 1), not the Map default method (API 24).
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> MODEL_CLASS_COUNTS =
            new java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>();

    private static final java.lang.reflect.Method NONE;
    static {
        java.lang.reflect.Method sentinel = null;
        try {
            sentinel = Object.class.getMethod("hashCode");
        } catch (NoSuchMethodException ignored) {
            // unreachable
        }
        NONE = sentinel;
    }

    private SponsoredCardFilter() {
    }

    /**
     * Injected at the top of the search adapter's add method. Returns true iff the
     * item being added wraps a sponsored result card, in which case the patch skips
     * the add (the card never enters the list). Fail-open in every error path.
     *
     * @param item the obfuscated item wrapper ({@code bkvx}); its no-arg accessor
     *             returns the card view-model.
     */
    public static boolean shouldSkipItem(Object item) {
        try {
            if (!versionLogged) {
                versionLogged = true;
                Log.i(TAG, "SponsoredCardFilter active: " + VERSION);
            }
            long total = TOTAL.incrementAndGet();
            if (item == null) {
                return false;
            }

            Object model = itemModel(item);
            String modelClass = model == null ? "null" : model.getClass().getSimpleName();
            if (DEBUG) {
                recordClass(modelClass);
                if (total % 200 == 0) {
                    Log.i(TAG, "CardSkipStats v=" + VERSION + " total=" + total
                            + " skipped=" + SKIPPED.get() + " classes=" + classStats());
                }
            }

            // Cheap gate: only the result-card view-model is a candidate. This
            // short-circuits the global add chokepoint for every other Maps list
            // before any proto serialization work.
            if (!CARD_MODEL_SIMPLE_NAME.equals(modelClass)) {
                return false;
            }

            String[] status = {"ok"};
            byte[] bytes = cardElementBytes(model, status);
            boolean ad = bytesAreAd(bytes);
            if (ad) {
                SKIPPED.incrementAndGet();
            }
            if (DEBUG) {
                Log.i(TAG, "CardSkip v=" + VERSION + " model=" + modelClass + " ad=" + ad
                        + " act=" + (ad ? "SKIP" : "keep")
                        + " protoPath=" + status[0]
                        + " sz=" + (bytes == null ? -1 : bytes.length)
                        + " tokens[" + tokenCounts(bytes) + "]");
            }
            return ad;
        } catch (Throwable t) {
            Log.i(TAG, "shouldSkipItem failed: " + t);
            return false;
        }
    }

    /** Resolves the item wrapper's model via its no-arg {@code a()} accessor, or null. */
    private static Object itemModel(Object item) {
        try {
            java.lang.reflect.Method m = MODEL_ACCESSOR.get(item.getClass());
            if (m == null) {
                try {
                    m = item.getClass().getMethod("a");
                    if (m.getReturnType() == void.class || m.getParameterTypes().length != 0) {
                        m = NONE;
                    }
                } catch (Throwable t) {
                    m = NONE;
                }
                MODEL_ACCESSOR.put(item.getClass(), m);
            }
            return m == NONE ? null : m.invoke(item);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void recordClass(String name) {
        java.util.concurrent.atomic.AtomicLong c = MODEL_CLASS_COUNTS.get(name);
        if (c == null && MODEL_CLASS_COUNTS.size() < 100) {
            c = new java.util.concurrent.atomic.AtomicLong();
            java.util.concurrent.atomic.AtomicLong prev = MODEL_CLASS_COUNTS.putIfAbsent(name, c);
            if (prev != null) {
                c = prev;
            }
        }
        if (c != null) {
            c.incrementAndGet();
        }
    }

    private static String classStats() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : MODEL_CLASS_COUNTS.entrySet()) {
            if (!first) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append('=').append(e.getValue().get());
            first = false;
        }
        return sb.append(']').toString();
    }

    /**
     * Serialises the card's own Element proto ({@code aiwy.a (aiwz) -> .a (crvb)})
     * to bytes, or null if navigation fails. Scanning the card's own Element (not a
     * graph walk) avoids the shared template catalog. Returning null leaves the card
     * visible (fail-safe: organic results are never hidden on a structure change).
     * [status] is set to a short reason code for the debug log.
     */
    private static byte[] cardElementBytes(Object model, String[] status) {
        Object aiwz = fieldValue(model, "a");
        if (aiwz == null) {
            status[0] = "null-aiwz";
            return null;
        }
        Object crvb = fieldValue(aiwz, "a"); // the Element message
        if (crvb == null) {
            status[0] = "null-crvb";
            return null;
        }
        java.lang.reflect.Method toBytes = protoSerializer(crvb.getClass());
        if (toBytes == null) {
            status[0] = "not-proto:" + crvb.getClass().getSimpleName();
            return null;
        }
        try {
            int size = memoizedSize(crvb);
            if (size > 1048576) {
                status[0] = "too-large:" + size;
                return null;
            }
            byte[] bytes = (byte[]) toBytes.invoke(crvb);
            status[0] = bytes == null ? "ser-null" : "ok";
            return bytes;
        } catch (Throwable t) {
            status[0] = "exception:" + t.getClass().getSimpleName();
            return null;
        }
    }

    /**
     * True if the serialized Element bytes mark a sponsored card. Tiered to avoid
     * both false positives (boilerplate) and false negatives (template renames):
     *  - a strong ad-only marker ({@code place_tile_ad} / {@code XGMMPlaceTileAds}),
     *    or
     *  - the ad-click/tracking tokens ({@code aclk}/{@code adurl}/{@code gclid})
     *    occurring at least [AD_CLICK_THRESHOLD] times in total (organic cards have
     *    zero; sponsored cards have many).
     * Confirmed by comparing organic vs sponsored result cards on device.
     */
    @android.annotation.SuppressLint("NewApi")
    private static boolean bytesAreAd(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        String ascii = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        for (String marker : STRONG_AD_MARKERS) {
            if (ascii.contains(marker)) {
                return true;
            }
        }
        int adClicks = 0;
        for (String token : AD_CLICK_TOKENS) {
            adClicks += countOf(ascii, token);
            if (adClicks >= AD_CLICK_THRESHOLD) {
                return true;
            }
        }
        return false;
    }

    /** "tok=N tok=N ..." counts of the DEBUG_TOKENS in the Element bytes (DEBUG only). */
    @android.annotation.SuppressLint("NewApi")
    private static String tokenCounts(byte[] bytes) {
        if (bytes == null) {
            return "null";
        }
        String ascii = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        StringBuilder sb = new StringBuilder();
        for (String tok : DEBUG_TOKENS) {
            int c = countOf(ascii, tok);
            if (c > 0) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(tok).append('=').append(c);
            }
        }
        return sb.toString();
    }

    private static int countOf(String haystack, String needle) {
        int n = 0;
        int i = haystack.indexOf(needle);
        while (i >= 0) {
            n++;
            i = haystack.indexOf(needle, i + needle.length());
        }
        return n;
    }

    /** Value of the named declared field (searched up the class hierarchy), or null. */
    private static Object fieldValue(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
                // try superclass
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static java.lang.reflect.Method protoSerializer(Class<?> type) {
        java.lang.reflect.Method cached = PROTO_SERIALIZER.get(type);
        if (cached != null) {
            return cached == NONE ? null : cached;
        }
        java.lang.reflect.Method m;
        try {
            m = type.getMethod("toByteArray");
            if (m.getReturnType() != byte[].class || m.getParameterTypes().length != 0) {
                m = null;
            }
        } catch (Throwable t) {
            m = null;
        }
        PROTO_SERIALIZER.put(type, m == null ? NONE : m);
        return m;
    }

    private static int memoizedSize(Object proto) {
        try {
            Object v = proto.getClass().getMethod("getMemoizedSerializedSize").invoke(proto);
            int size = v instanceof Integer ? (Integer) v : 0;
            return size > 0 ? size : 0;
        } catch (Throwable t) {
            return 0;
        }
    }
}
