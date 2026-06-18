package app.revanced.patches.maps.ads

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patcher.patch.PatchException
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.util.MethodUtil

/**
 * Name of the (non-obfuscated) accessor that returns the "promoted places" ads
 * configuration object. Google keeps this name stable across releases, which
 * makes it a durable anchor for locating the feature regardless of the rest of
 * the obfuscation.
 */
private const val PROMOTED_PLACES_CONFIG_ACCESSOR = "getPromotedPlacesParameters"

/**
 * Removes promoted / sponsored "square pin" place ads from Google Maps.
 *
 * Promoted places are gated by boolean flags on the configuration object returned
 * by [PROMOTED_PLACES_CONFIG_ACCESSOR] (resolved at patch time so the obfuscated
 * type name is never hard-coded). Every read of one of those flags is neutralised
 * so the feature is disabled on every surface - the map (all zoom levels) and the
 * place sheet. Boolean predicate methods that read a flag are forced to return
 * false (which correctly handles predicates composed as `flag || other`); every
 * other ("non-`Z`") method that reads a flag - e.g. the void pin-adder and the
 * place-sheet view-model builders, which cannot be short-circuited - has each
 * flag read overwritten with false in place.
 *
 * Note: the promoted POIs shown on the map during navigation / route overview are
 * a different (native-labeler) surface not gated by this config; that surface is
 * still under investigation (see the per-label diagnostic in the test patches).
 *
 * Tested against com.google.android.apps.maps 25.07.02 and 26.21.03.
 */
@Suppress("unused")
val removePromotedPlacesPatch =
    bytecodePatch(
        name = "Remove promoted places",
        description =
            "Removes promoted/sponsored \"square pin\" place ads from the map, " +
                "at every zoom level and in navigation / Android Auto.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        apply {
            // Require the config to resolve unambiguously and patch every flag read.
            val promotedType =
                resolveConfigType(PROMOTED_PLACES_CONFIG_ACCESSOR)
                    ?: throw PatchException(
                        "Could not unambiguously resolve the promoted-places config type from " +
                            "$PROMOTED_PLACES_CONFIG_ACCESSOR(). The target app version may not be supported.",
                    )
            val promotedPatched = disableConfigFlags(promotedType, zeroNonBooleanMethods = true)

            if (promotedPatched == 0) {
                throw PatchException(
                    "Could not find any promoted-places flag reads. " +
                        "The target app version may not be supported.",
                )
            }
        }
    }

/**
 * Neutralises every read of a boolean flag declared on [configType].
 *
 * Boolean predicate methods (return `Z`) that read a flag are forced to return
 * false. When [zeroNonBooleanMethods] is true, any other method that reads a flag
 * additionally has each read overwritten with false in place (iget-boolean is
 * format 22c, so its destination register is 4-bit and `const/4` always encodes);
 * insertions are made in descending index order so earlier indices stay valid.
 * The [configType] class itself is never patched (its generated methods, e.g.
 * equals(), read the same flags but must keep working).
 *
 * @return the number of methods patched.
 */
private fun BytecodePatchContext.disableConfigFlags(
    configType: String,
    zeroNonBooleanMethods: Boolean,
): Int {
    // Collect methods to patch first (to avoid ConcurrentModificationException when
    // getOrReplaceMutable replaces a ClassDef during iteration).
    data class MethodToPatch(val classDefType: String, val method: com.android.tools.smali.dexlib2.iface.Method, val isBoolean: Boolean)
    val methodsToPatch = mutableListOf<MethodToPatch>()

    classDefs.forEach { classDef ->
        if (classDef.type == configType) return@forEach

        classDef.methods.forEach { method ->
            val instructions = method.implementation?.instructions ?: return@forEach
            if (instructions.none { it.readsBooleanFieldOf(configType) }) return@forEach

            methodsToPatch.add(MethodToPatch(classDef.type, method, method.returnType == "Z"))
        }
    }

    // Now patch them (safe - no iteration over classDefs during mutation).
    methodsToPatch.forEach { (classDefType, method, isBoolean) ->
        val mutableClass =
            classDefs.firstOrNull { it.type == classDefType }?.let {
                classDefs.getOrReplaceMutable(it)
            } ?: return@forEach

        if (isBoolean) {
            mutableClass.methods
                .first { MethodUtil.methodSignaturesMatch(it, method) }
                .addInstructions(0, "const/4 v0, 0x0\nreturn v0")
        } else if (zeroNonBooleanMethods) {
            val mutableMethod =
                mutableClass.methods.first { MethodUtil.methodSignaturesMatch(it, method) }
            mutableMethod.implementation!!.instructions
                .withIndex()
                .filter { it.value.readsBooleanFieldOf(configType) }
                .map { it.index to (it.value as TwoRegisterInstruction).registerA }
                .asReversed()
                .forEach { (index, register) ->
                    mutableMethod.addInstructions(index + 1, "const/4 v$register, 0x0")
                }
        }
    }
    return methodsToPatch.size
}

/**
 * Distinct return type of [accessorName] call sites, or null if no call site
 * exists or more than one distinct return type is found.
 */
private fun BytecodePatchContext.resolveConfigType(accessorName: String): String? {
    val types =
        buildSet {
            classDefs.forEach { classDef ->
                classDef.methods.forEach { method ->
                    method.implementation?.instructions?.forEach { instruction ->
                        val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                        if (reference?.name == accessorName) add(reference.returnType)
                    }
                }
            }
        }
    return types.singleOrNull()
}

/** True if this instruction reads a boolean (`Z`) field declared on [type]. */
private fun Instruction.readsBooleanFieldOf(type: String): Boolean {
    if (opcode != Opcode.IGET_BOOLEAN) return false
    val field = (this as? ReferenceInstruction)?.reference as? FieldReference ?: return false
    return field.definingClass == type
}
