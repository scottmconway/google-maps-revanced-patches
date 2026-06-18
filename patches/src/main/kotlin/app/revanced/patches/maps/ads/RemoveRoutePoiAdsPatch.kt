package app.revanced.patches.maps.ads

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.util.MethodUtil

/**
 * Removes the promoted POIs shown on the map at the route-overview step.
 *
 * Those POIs are placed by per-layer marker controllers (one per zoom-level /
 * surface) that take a promoted-POI feed protobuf and build a map marker for each
 * element of its repeated list. Each such builder starts by calling its own no-arg
 * "clear" method (removing previously placed markers) and then, if the feed is
 * non-empty, adds a marker per element; the app already returns early - after the
 * clear - when the feed is empty.
 *
 * Rather than hard-coding the obfuscated feed type, this patch resolves it
 * structurally: the feed is the protobuf **message** (a type whose superclass chain
 * declares the non-obfuscated `toByteArray()[B`, which only message classes inherit -
 * not the proto *builder* base) that is consumed by two or more "clear-then-rebuild"
 * builders (void methods taking exactly that feed type, whose first instruction is a
 * self no-arg `clear` call and which read a field off the feed). The route-overview
 * feed is the unique such message (multiple per-layer builders consume it); ordinary
 * code does not match because non-proto types and the proto builder base lack
 * `toByteArray`, and one-off consumers do not reach the two-builder threshold.
 *
 * The patch makes every builder of that feed take the empty-feed path
 * unconditionally: it injects `return-void` immediately after the leading clear, so
 * existing promoted markers are removed and none are added. This mirrors a state the
 * app itself produces (an empty feed), so it is low-risk and needs no register
 * allocation.
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val removeRoutePoiAdsPatch =
    bytecodePatch(
        name = "Remove route overview POI ads",
        description = "Removes promoted POIs shown on the map at the route-overview step.",
    ) {
        compatibleWith("com.google.android.apps.maps")

        apply {
            // Collect "clear-then-rebuild" builders, grouped by the feed type they consume.
            val buildersByFeedType = HashMap<String, MutableList<Pair<ClassDef, Method>>>()

            classDefs.forEach { classDef ->
                classDef.methods.forEach { method ->
                    if (method.returnType != "V") return@forEach
                    if (method.parameterTypes.size != 1) return@forEach
                    val feedType = method.parameterTypes.first().toString()
                    if (!feedType.startsWith("L")) return@forEach

                    val instructions = method.implementation?.instructions?.toList() ?: return@forEach

                    // First instruction must be the builder's own no-arg void "clear".
                    val first = instructions.firstOrNull() ?: return@forEach
                    val firstIsClear =
                        first.opcode == Opcode.INVOKE_VIRTUAL &&
                            ((first as? ReferenceInstruction)?.reference as? MethodReference)?.let {
                                it.definingClass == classDef.type &&
                                    it.parameterTypes.isEmpty() &&
                                    it.returnType == "V"
                            } == true
                    if (!firstIsClear) return@forEach

                    // Must read a field off the feed (i.e. actually consume it).
                    val readsFeedField =
                        instructions.any { instruction ->
                            instruction.opcode == Opcode.IGET_OBJECT &&
                                ((instruction as? ReferenceInstruction)?.reference as? FieldReference)
                                    ?.definingClass == feedType
                        }
                    if (!readsFeedField) return@forEach

                    buildersByFeedType.getOrPut(feedType) { mutableListOf() }.add(classDef to method)
                }
            }

            // The feed type is the protobuf message consumed by the most such builders,
            // requiring those builders to span at least two distinct classes (the route
            // overview places markers via several per-layer controllers) - which rules
            // out an ordinary single-class proto pipeline.
            val feedType =
                buildersByFeedType.entries
                    .filter { (type, builders) ->
                        builders.size >= 2 &&
                            builders.map { it.first.type }.distinct().size >= 2 &&
                            isProtoMessage(type)
                    }
                    .maxByOrNull { it.value.size }
                    ?.key
                    ?: return@apply

            // Patch the builders (safe - pairs hold classDefType, not ClassDef reference).
            buildersByFeedType.getValue(feedType).forEach { (classDef, method) ->
                val mutableClass = classDefs.getOrReplaceMutable(classDef)
                // Insert the early return right after the leading clear call (index 1).
                mutableClass.methods
                    .first { MethodUtil.methodSignaturesMatch(it, method) }
                    .addInstructions(1, "return-void")
            }
        }
    }

/**
 * True if [type] is a protobuf *message*: walking its superclass chain reaches a
 * class that declares the non-obfuscated no-arg `toByteArray()[B`. Message classes
 * inherit this from the generated-message base; the proto *builder* base does not
 * declare it, which keeps the proto builder type from being mistaken for a feed.
 */
private fun BytecodePatchContext.isProtoMessage(type: String): Boolean {
    var current: ClassDef? = classDefs.firstOrNull { it.type == type }
    var depth = 0
    while (current != null && depth < 5) {
        val declaresToByteArray =
            current.methods.any { method ->
                method.name == "toByteArray" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "[B"
            }
        if (declaresToByteArray) return true
        val superType = current.superclass ?: return false
        current = classDefs.firstOrNull { it.type == superType }
        depth++
    }
    return false
}
