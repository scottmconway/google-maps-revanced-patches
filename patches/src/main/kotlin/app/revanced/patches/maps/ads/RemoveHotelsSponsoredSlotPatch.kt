package app.revanced.patches.maps.ads

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.firstImmutableClassDefOrNull
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.util.MethodUtil

private const val LOG_ELIGIBILITY_CALL =
    "Lapp/revanced/extension/maps/MapUiHider;->hotelsEligibilityChecked()V"

private const val LOG_VIEW_CALL =
    "Lapp/revanced/extension/maps/MapUiHider;->hotelsViewRequested()V"

/**
 * Removes the sponsored result shown in the Hotels (and similarly-rendered)
 * search listing.
 *
 * Unlike normal search results (server-driven `aiwy` cards handled by the
 * result-card filter), the Hotels sponsored result is a dedicated ad slot whose
 * view-model is located by its structural signature. The Curvular renderer reads
 * two properties off the view-model: an eligibility flag (the no-arg `boolean`
 * accessor) that gates the slot's visibility, and the ad view (a no-arg accessor
 * returning the ad-view type) used as its content. This patch neutralises both:
 *  - the eligibility accessor is forced to return `false`, so the renderer treats
 *    the slot as not-visible (the framework's own hide path); and
 *  - the ad-view accessors (the no-arg methods returning the duplicated reference
 *    type) are forced to return `null`, so any consumer that reads the content gets
 *    no ad view.
 *
 * Organic results use a different pipeline and are untouched. No obfuscated names
 * are hard-coded; the slot is found by its structural signature and its methods by
 * shape.
 *
 * Fail-soft by design: co-applied with the ad-removal bundle, so it must never
 * throw; if the slot cannot be located the patch no-ops.
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val removeHotelsSponsoredSlotPatch =
    bytecodePatch(
        name = "Remove Hotels sponsored slot",
        description = "Removes the sponsored result in the Hotels search listing.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        extendWith("extensions/extension.rve")

        apply {
            // The sponsored ad-slot view-model, matched structurally (no string/type anchor):
            // implements exactly one interface, has a seven-parameter constructor whose last
            // parameter is a Runnable, exposes a no-arg boolean eligibility accessor, and
            // exposes two no-arg accessors returning the same reference type (the ad-view
            // getter and its sibling).
            val classDef =
                firstImmutableClassDefOrNull {
                    interfaces.size == 1 &&
                        methods.any { method ->
                            method.name == "<init>" &&
                                method.parameterTypes.size == 7 &&
                                method.parameterTypes.last().toString() == "Ljava/lang/Runnable;"
                        } &&
                        methods
                            .filter { it.parameterTypes.isEmpty() && it.returnType.startsWith("L") }
                            .groupingBy { it.returnType }
                            .eachCount()
                            .any { it.value >= 2 } &&
                        methods.any { it.returnType == "Z" && it.parameterTypes.isEmpty() }
                } ?: return@apply

            // Eligibility gate: force the no-arg boolean accessor to false (the renderer
            // treats the slot as not-visible). Only the matched method is touched, so any
            // other boolean on the class keeps working.
            classDef.methods.firstOrNull {
                it.returnType == "Z" && it.parameterTypes.isEmpty()
            }?.let { eligibility ->
                classDefs.getOrReplaceMutable(classDef).methods
                    .first { MethodUtil.methodSignaturesMatch(it, eligibility) }
                    .addInstructions(
                        0,
                        "invoke-static {}, $LOG_ELIGIBILITY_CALL\n" +
                            "const/4 v0, 0x0\n" +
                            "return v0",
                    )
            }

            // The ad-view type = the reference type returned by two (or more) no-arg
            // accessors (the content getter and its sibling).
            val adViewType =
                classDef.methods
                    .filter { it.parameterTypes.isEmpty() && it.returnType.startsWith("L") }
                    .groupingBy { it.returnType }
                    .eachCount()
                    .filter { it.value >= 2 }
                    .keys
                    .firstOrNull()
                    ?: return@apply

            // Ad-view accessors: no-arg methods returning the ad-view type -> log + null.
            classDef.methods.forEach { method ->
                if (method.parameterTypes.isNotEmpty() || method.returnType != adViewType) return@forEach
                classDefs.getOrReplaceMutable(classDef).methods
                    .first { MethodUtil.methodSignaturesMatch(it, method) }
                    .addInstructions(
                        0,
                        "invoke-static {}, $LOG_VIEW_CALL\n" +
                            "const/4 v0, 0x0\n" +
                            "return-object v0",
                    )
            }
        }
    }
