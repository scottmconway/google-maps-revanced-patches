package app.revanced.patches.maps.net

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.firstImmutableClassDefOrNull
import app.revanced.patcher.firstImmutableMethodOrNull
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.util.MethodUtil

/**
 * Anti-telemetry patch: stops the app sending navigation-logging telemetry to
 * `/google.internal.mothership.maps.mobilemaps.navigationlogging.v1.MobileMapsNavigationLoggingService/ReportNavigationLogging`.
 *
 * The navigation-logging client (located by its distinctive GWS-stats strings)
 * buffers per-event requests and uploads them in batches. Rather than fabricating a
 * fake gRPC response at the shared call funnel (risky), this patch neutralises the
 * client itself:
 *  - every ingest method - resolved structurally as the void methods whose first
 *    parameter is the buffered request type (the request type is the most common
 *    first-parameter reference type among the client's void methods) - is made a
 *    no-op, so no request is ever buffered (which also prevents the upload, since
 *    the uploader skips an empty buffer, and avoids unbounded buffer growth); and
 *  - the upload method - the `(long, boolean)` void method - is made a no-op too,
 *    as a defence-in-depth guarantee.
 *
 * No obfuscated class or method names are hard-coded; the client is found by its
 * strings and its methods by signature shape. Other RPCs and navigation itself are
 * unaffected. Ships in the default ad-removal module.
 *
 * Fail-soft: if the client cannot be located, the patch no-ops.
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val blockNavigationLoggingPatch =
    bytecodePatch(
        name = "Block navigation logging",
        description = "Stops the app sending ReportNavigationLogging telemetry requests.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        apply {
            // The navigation-logging client, anchored on the distinctive GWS-stats strings
            // it builds in its debug-dump method (so the obfuscated class name isn't hard-coded).
            val classDef =
                firstImmutableMethodOrNull(
                    ", GWS successful rpcs: ",
                    ", GWS pending requests: ",
                )?.let { firstImmutableClassDefOrNull(it.definingClass) } ?: return@apply

            // The buffered request type = the most common first-parameter reference type
            // among the client's void methods (the ingest methods all take it).
            val requestType =
                classDef.methods
                    .filter { it.returnType == "V" }
                    .mapNotNull { it.parameterTypes.firstOrNull()?.toString() }
                    .filter { it.startsWith("L") }
                    .groupingBy { it }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key

            classDef.methods.forEach { method ->
                if (method.returnType != "V") return@forEach
                val params = method.parameterTypes.map { it.toString() }

                val isIngest = requestType != null && params.firstOrNull() == requestType
                val isUpload = params == listOf("J", "Z")
                if (!isIngest && !isUpload) return@forEach

                classDefs.getOrReplaceMutable(classDef).methods
                    .first { MethodUtil.methodSignaturesMatch(it, method) }
                    .addInstructions(0, "return-void")
            }
        }
    }
