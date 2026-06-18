package app.revanced.patches.maps.ads

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.util.MethodUtil

/**
 * Non-obfuscated Material widget the main bottom bar (id `bottom_nav`) is cast to.
 * Wherever app code obtains the bar it casts the `findViewById` result to this
 * type, so the cast is a stable, version-independent anchor (no obfuscated class
 * name or per-build resource id is needed).
 */
private const val BOTTOM_NAV_VIEW_TYPE =
    "Lcom/google/android/material/bottomnavigation/BottomNavigationView;"

private const val HIDE_CALL =
    "Lapp/revanced/extension/maps/MapUiHider;->hideBottomNav(Landroid/view/View;)V"

/**
 * Hides the bottom navigation bar ("Explore" / "You" / "Contribute") so the map
 * view gets the full height.
 *
 * The bar is the Material `BottomNavigationView`. Its obfuscated presenter
 * re-fetches it (via `findViewById` + a cast to [BOTTOM_NAV_VIEW_TYPE]) in each
 * method that touches it. Rather than pinning the obfuscated presenter class or the
 * per-build resource id, this patch injects a call to collapse the view
 * (`setVisibility(GONE)`) immediately after every cast to that Material type, in any
 * class - so the bar is hidden as soon as it is obtained and re-hidden after any
 * later state change, on whatever (obfuscated) classes hold it.
 *
 * Fail-soft by design: it is co-applied (via `removeSponsoredSearchPatch`'s
 * `dependsOn`) alongside the ad-removal patches, so it must never throw. If the cast
 * is absent in a future app version it simply no-ops; the runtime extension log
 * ([app.revanced.extension.maps.MapUiHider]) confirms whether the hook fired.
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val hideBottomNavBarPatch =
    bytecodePatch(
        name = "Hide bottom navigation bar",
        description = "Hides the Explore / You / Contribute bottom bar to enlarge the map.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        extendWith("extensions/extension.rve")

        apply {
            // Collect cast sites first (to avoid ConcurrentModificationException when
            // getOrReplaceMutable replaces a ClassDef during iteration).
            data class CastSite(
                val classDefType: String,
                val method: com.android.tools.smali.dexlib2.iface.Method,
                val sites: List<Pair<Int, com.android.tools.smali.dexlib2.iface.instruction.Instruction>>,
            )
            val castSitesToPatch = mutableListOf<CastSite>()

            classDefs.forEach { classDef ->
                classDef.methods.forEach methods@{ method ->
                    val instructions = method.implementation?.instructions?.toList() ?: return@methods

                    // Every cast to the Material BottomNavigationView marks the bar view;
                    // the cast's register holds it. Inject after each cast (right-to-left
                    // so earlier indices stay valid when a method has several).
                    val castSites =
                        instructions.withIndex().filter { (_, instruction) ->
                            instruction.opcode == Opcode.CHECK_CAST &&
                                ((instruction as? ReferenceInstruction)?.reference as? TypeReference)
                                    ?.type == BOTTOM_NAV_VIEW_TYPE
                        }.map { it.index to it.value }

                    if (castSites.isNotEmpty()) {
                        castSitesToPatch.add(CastSite(classDef.type, method, castSites))
                    }
                }
            }

            // Now patch them (safe - no iteration over classDefs during mutation).
            castSitesToPatch.forEach { (classDefType, method, sites) ->
                val mutableClass =
                    classDefs.firstOrNull { it.type == classDefType }?.let {
                        classDefs.getOrReplaceMutable(it)
                    } ?: return@forEach

                val mutableMethod =
                    mutableClass.methods.first { MethodUtil.methodSignaturesMatch(it, method) }

                sites.asReversed().forEach { (index, instruction) ->
                    val viewRegister = (instruction as OneRegisterInstruction).registerA
                    // Non-range invoke can only address v0..v15.
                    if (viewRegister > 15) return@forEach
                    mutableMethod.addInstructions(
                        index + 1,
                        "invoke-static {v$viewRegister}, $HIDE_CALL",
                    )
                }
            }
        }
    }
