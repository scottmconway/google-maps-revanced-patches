package app.revanced.patches.maps.ads

import app.revanced.patcher.extensions.ExternalLabel
import app.revanced.patcher.extensions.addInstructionsWithLabels
import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.util.MethodUtil

private const val LIST_TYPE = "Ljava/util/List;"

private const val SKIP_CALL =
    "Lapp/revanced/extension/maps/SponsoredCardFilter;->" +
        "shouldSkipItem(Ljava/lang/Object;)Z"

/**
 * Removes sponsored result cards from the search-results list.
 *
 * The cards are server-driven YouTube Elements with no local "is ad" flag; the
 * sponsored signal is only present inside a card's serialized Element proto (an ad
 * card uniquely renders the `place_tile_ad` template + ad-click tracking tokens,
 * whereas organic cards render `place_tile`). The card view-models flow into the
 * search adapter's backing list via the adapter data-manager's "add item" method.
 *
 * Hiding the bound row at the view layer is unreliable (the holder's itemView is a
 * single shared, recycling container), so this patch filters at the DATA layer: it
 * injects a guard at the top of that add method which asks the extension whether the
 * item being added is a sponsored card, and returns early (skipping the add) when it
 * is. The adapter therefore never sees the sponsored cards - correct item count, no
 * view manipulation, robust to recycling.
 *
 * The add method is located structurally (no obfuscated names): it is an "item
 * wrapper" adder - a `void` method taking a single reference parameter that it adds
 * to a `java.util.List` field of its own class, where that class also exposes a
 * no-arg `int` getter returning that list's `size()` (the adapter's item count), and
 * where the parameter type itself has a no-arg reference-returning accessor (the
 * wrapper's model getter). The search item-wrapper is identified as the parameter
 * type consumed by two or more such adders; only adders with a scratch register are
 * hooked (so the injected guard never clobbers a parameter or `this`).
 *
 * The extension is fail-open: any reflection / serialization failure, or a
 * non-result-card model, yields `false` so the item is kept - which also makes the
 * structural match safe, since a stray non-card adder simply never skips anything.
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val removeSponsoredResultCardsPatch =
    bytecodePatch(
        name = "Remove sponsored result cards",
        description = "Removes sponsored cards from the Maps search-results list.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        extendWith("extensions/extension.rve")

        apply {
            // Collect item-wrapper "add" methods, grouped by the wrapper type they take.
            val addersByWrapper = HashMap<String, MutableList<Pair<ClassDef, Method>>>()

            classDefs.forEach { classDef ->
                val listFieldsWithSizeGetter =
                    classDef.methods
                        .filter { it.returnType == "I" && it.parameterTypes.isEmpty() }
                        .mapNotNull { sizeGetterListField(it, classDef.type) }
                        .toSet()
                if (listFieldsWithSizeGetter.isEmpty()) return@forEach

                classDef.methods.forEach { method ->
                    if (method.returnType != "V" || method.parameterTypes.size != 1) return@forEach
                    // Must be an instance method: the injected guard reads p1 (the item)
                    // and a scratch v0, which assume `this` occupies p0.
                    if (AccessFlags.STATIC.isSet(method.accessFlags)) return@forEach
                    val wrapperType = method.parameterTypes.first().toString()
                    if (!wrapperType.startsWith("L")) return@forEach
                    if (!addsToListField(method, classDef.type, listFieldsWithSizeGetter)) return@forEach
                    if (!hasNoArgReferenceAccessor(wrapperType)) return@forEach

                    addersByWrapper.getOrPut(wrapperType) { mutableListOf() }.add(classDef to method)
                }
            }

            // The search item-wrapper is the type consumed by the most such adders
            // (more than one), which distinguishes it from incidental single adders.
            val wrapperType =
                addersByWrapper.entries
                    .filter { it.value.size >= 2 }
                    .maxByOrNull { it.value.size }
                    ?.key
                    ?: return@apply

            // Patch the adders (safe - pairs hold ClassDef, not a reference that invalidates).
            addersByWrapper.getValue(wrapperType).forEach { (classDef, method) ->
                val implementation = method.implementation ?: return@forEach
                // Instance method with one single-width reference parameter:
                // registers = locals + 2 (this + param); param = last register, and a
                // scratch local v0 exists only when locals >= 1.
                val locals = implementation.registerCount - 2
                val parameterRegister = implementation.registerCount - 1
                if (locals < 1 || parameterRegister > 15) return@forEach

                val mutableClass = classDefs.getOrReplaceMutable(classDef)
                val mutableMethod =
                    mutableClass.methods.first { MethodUtil.methodSignaturesMatch(it, method) }

                mutableMethod.addInstructionsWithLabels(
                    0,
                    """
                    invoke-static { p1 }, $SKIP_CALL
                    move-result v0
                    if-eqz v0, :revanced_keep
                    return-void
                """,
                    ExternalLabel("revanced_keep", mutableMethod.implementation!!.instructions.first()),
                )
            }
        }
    }

/**
 * If [method] (a no-arg `int` getter) returns the `size()` of a `java.util.List`
 * field declared on [classType], the name of that field; otherwise null.
 */
private fun sizeGetterListField(
    method: Method,
    classType: String,
): String? {
    val instructions = method.implementation?.instructions ?: return null
    val callsListSize =
        instructions.any {
            val reference = (it as? ReferenceInstruction)?.reference as? MethodReference
            reference?.definingClass == LIST_TYPE && reference.name == "size"
        }
    if (!callsListSize) return null
    return instructions.firstNotNullOfOrNull {
        if (it.opcode != Opcode.IGET_OBJECT) return@firstNotNullOfOrNull null
        val field = (it as? ReferenceInstruction)?.reference as? FieldReference ?: return@firstNotNullOfOrNull null
        if (field.definingClass == classType && field.type == LIST_TYPE) field.name else null
    }
}

/**
 * True if [method] adds to a `java.util.List` field of [classType] whose name is in
 * [listFields] (i.e. the list backing the adapter's item count).
 */
private fun addsToListField(
    method: Method,
    classType: String,
    listFields: Set<String>,
): Boolean {
    val instructions = method.implementation?.instructions ?: return false
    val callsListAdd =
        instructions.any {
            val reference = (it as? ReferenceInstruction)?.reference as? MethodReference
            reference?.definingClass == LIST_TYPE && reference.name == "add"
        }
    if (!callsListAdd) return false
    return instructions.any {
        if (it.opcode != Opcode.IGET_OBJECT) return@any false
        val field = (it as? ReferenceInstruction)?.reference as? FieldReference ?: return@any false
        field.definingClass == classType && field.type == LIST_TYPE && field.name in listFields
    }
}

/** True if [type] declares a no-arg method returning a reference type (model getter). */
private fun BytecodePatchContext.hasNoArgReferenceAccessor(type: String): Boolean {
    val classDef = classDefs.firstOrNull { it.type == type } ?: return false
    return classDef.methods.any {
        it.parameterTypes.isEmpty() && it.returnType.startsWith("L")
    }
}
