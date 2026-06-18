package app.revanced.patches.maps.ads

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patcher.patch.PatchException
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.util.MethodUtil

/**
 * Stable, non-obfuscated accessor returning the (general/search) ads
 * configuration object.
 */
private const val ADS_CONFIG_ACCESSOR = "getAdsParameters"

private const val VIEW_GROUP = "Landroid/view/ViewGroup;"
private const val REMOVE_ALL_VIEWS = "removeAllViews"

/** Stable string that anchors the ad-surface enum (search-list / place-sheet). */
private const val SURFACE_ENUM_ANCHOR_STRING = "SEARCH_LIST_EXPANDED"

/** Interface implemented by sibling touch-handler classes, used to exclude them. */
private const val ON_TOUCH_LISTENER = "Landroid/view/View\$OnTouchListener;"

/** Stream method the ad-slot bind uses to detect an ad in the response. */
private const val ANY_MATCH = "anyMatch"

/**
 * Removes sponsored POIs shown for search results (e.g. searching "Hotels").
 *
 * Handles two surfaces:
 *  - the map-overlay sponsored popup, via a controller class identified by its
 *    config gate (a `getAdsParameters` + `and-int` bit test) and its render
 *    method (the only boolean method calling `ViewGroup.removeAllViews`); both
 *    are forced false; and
 *  - the sponsored row in the search RESULTS LIST, whose ad-slot wrapper bind
 *    method is short-circuited to clear the slot (see [hookAdSlotBind]).
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val removeSponsoredSearchPatch =
    bytecodePatch(
        name = "Remove sponsored search results",
        description = "Removes sponsored POIs from search results.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        // Co-apply the map promoted-places patch, the route-overview POI-ads patch,
        // the sponsored result-card filter, and the bottom-nav hider so a single patch
        // selection deploys the full set reliably (avoids depending on multi-select CLI
        // behaviour). Remove a hider from this list to make it opt-in.
        dependsOn(
            removePromotedPlacesPatch,
            removeRoutePoiAdsPatch,
            removeSponsoredResultCardsPatch,
            removeHotelsSponsoredSlotPatch,
            hideBottomNavBarPatch,
            app.revanced.patches.maps.net.blockNavigationLoggingPatch,
        )

        apply {
            val targets =
                buildList {
                    classDefs.forEach { classDef ->
                        val gates = mutableListOf<Method>()
                        val renderers = mutableListOf<Method>()

                        classDef.methods.forEach { method ->
                            if (method.returnType != "Z") return@forEach
                            val instructions = method.implementation?.instructions ?: return@forEach

                            val readsAdsConfig =
                                instructions.any {
                                    val reference = (it as? ReferenceInstruction)?.reference
                                    (reference as? MethodReference)?.name == ADS_CONFIG_ACCESSOR
                                }
                            val masksBitfield = instructions.any { it.opcode in AND_OPCODES }
                            if (readsAdsConfig && masksBitfield) gates += method

                            val rendersPopup =
                                instructions.any {
                                    val reference = (it as? ReferenceInstruction)?.reference as? MethodReference
                                    reference?.name == REMOVE_ALL_VIEWS && reference.definingClass == VIEW_GROUP
                                }
                            if (rendersPopup) renderers += method
                        }

                        // Only act on the search-ad controller: the class that contains
                        // the config gate. Its render method is hooked alongside it.
                        if (gates.isNotEmpty()) {
                            gates.forEach { add(classDef to it) }
                            renderers.forEach { add(classDef to it) }
                        }
                    }
                }

            if (targets.isEmpty()) {
                throw PatchException(
                    "Could not find the search-ads controller. " +
                        "The target app version may not be supported.",
                )
            }

            // Patch targets (safe - pairs hold ClassDef immutable snapshot, not a mutable ref).
            targets.forEach { (classDef, method) ->
                val mutableClass = classDefs.getOrReplaceMutable(classDef)
                mutableClass.methods
                    .first { MethodUtil.methodSignaturesMatch(it, method) }
                    .addInstructions(0, "const/4 v0, 0x0\nreturn v0")
            }

            // Sponsored row in the search RESULTS LIST. It is rendered through an
            // ad-slot wrapper that the results binder always constructs and then
            // populates from the response via its bind method. We short-circuit that
            // bind method to instead call the wrapper's own "clear" method (the same
            // call the bind already makes on its no-ad path), leaving the slot empty.
            hookAdSlotBind()
        }
    }

/**
 * Finds the search-list ad-slot wrapper and neutralises its response-bind method
 * so the slot is never populated with an ad.
 *
 * Identification (no reliance on obfuscated names):
 *  - the ad-surface enum is the class declaring [SURFACE_ENUM_ANCHOR_STRING];
 *  - the wrapper is the class that takes that enum as its first constructor
 *    parameter, is not one of the sibling touch-handlers, and has a single-arg
 *    `void` bind method that detects an ad via [ANY_MATCH];
 *  - that bind method already calls the wrapper's no-arg `void` "clear" method on
 *    its no-ad path - we reuse that call to empty the slot unconditionally.
 */
private fun BytecodePatchContext.hookAdSlotBind() {
    val surfaceEnumType =
        classDefs.firstOrNull { classDef ->
            classDef.methods.any { method ->
                method.implementation?.instructions?.any {
                    val reference = (it as? ReferenceInstruction)?.reference
                    (reference as? StringReference)?.string == SURFACE_ENUM_ANCHOR_STRING
                } == true
            }
        }?.type ?: return

    classDefs.forEach forEachClass@{ classDef ->
        if (ON_TOUCH_LISTENER in classDef.interfaces) return@forEachClass

        val takesSurfaceEnumFirst =
            classDef.methods.any { method ->
                method.name == "<init>" &&
                    method.parameterTypes.firstOrNull()?.toString() == surfaceEnumType
            }
        if (!takesSurfaceEnumFirst) return@forEachClass

        // The bind method: single parameter, returns void, detects an ad via anyMatch.
        val bindMethod =
            classDef.methods.firstOrNull { method ->
                method.returnType == "V" &&
                    method.parameterTypes.size == 1 &&
                    method.implementation?.instructions?.any {
                        val reference = (it as? ReferenceInstruction)?.reference as? MethodReference
                        reference?.name == ANY_MATCH
                    } == true
            } ?: return@forEachClass

        // The "clear" method it already calls: a no-arg void method on this class.
        val clearMethod =
            bindMethod.implementation!!.instructions.firstNotNullOfOrNull {
                val reference = (it as? ReferenceInstruction)?.reference as? MethodReference
                reference?.takeIf {
                    reference.definingClass == classDef.type &&
                        reference.parameterTypes.isEmpty() &&
                        reference.returnType == "V"
                }
            } ?: return@forEachClass

        // Safe: we're not in a classDefs.forEach anymore; this is inside hookAdSlotBind
        // which is called once after the main loop completes.
        val mutableClass = classDefs.getOrReplaceMutable(classDef)
        mutableClass.methods
            .first { MethodUtil.methodSignaturesMatch(it, bindMethod) }
            .addInstructions(
                0,
                "invoke-virtual { p0 }, ${classDef.type}->${clearMethod.name}()V\n" +
                    "return-void",
            )
    }
}

/** Bitwise-AND opcodes used to detect the search-ads bitfield mask test. */
private val AND_OPCODES =
    setOf(
        Opcode.AND_INT,
        Opcode.AND_INT_2ADDR,
        Opcode.AND_INT_LIT8,
        Opcode.AND_INT_LIT16,
        Opcode.AND_LONG,
        Opcode.AND_LONG_2ADDR,
    )
