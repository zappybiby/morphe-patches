/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3852
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.androidauto

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.addPatchInterface
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.reference.FieldReference

private const val SEARCH_PATCH_CLASS =
    "Lapp/morphe/extension/music/patches/AndroidAutoSearchPatch;"
private const val SEARCH_REQUEST =
    $$"Lapp/morphe/extension/music/patches/AndroidAutoSearchPatch$SearchRequest;"

/** Replaces Android Auto's online search while preserving YTM's caller checks and local Library search. */
internal fun hookSearchRequests() {
    val deliverSearchResultsMethod = SearchResultDeliveryFingerprint.method
    val searchRequestClass = mutableClassDefBy(deliverSearchResultsMethod.definingClass)
    val queryField = searchRequestClass.instanceFields.single { it.type == "Ljava/lang/String;" }
    searchRequestClass.addPatchInterface(SEARCH_REQUEST, "patch_query", queryField)
    searchRequestClass.addPatchInterface(
        SEARCH_REQUEST,
        "patch_deliverSearchResults",
        deliverSearchResultsMethod
    )
    val contentSupplierClass = mutableClassDefBy(ContentSupplierFingerprint.originalMethod.definingClass)
    val handleSearchRequestMethod = contentSupplierClass.methods.single {
        it.returnType == "V" && it.parameterTypes == listOf(searchRequestClass.type)
    }
    val instructions = handleSearchRequestMethod.instructions.toList()
    val callerContextReadIndex = instructions.indexOfFirst { instruction ->
        instruction.opcode == Opcode.IGET_OBJECT &&
                instruction.getReference<FieldReference>()?.let {
                    it.definingClass == searchRequestClass.type && it.type != "Ljava/lang/String;"
                } == true
    }
    // Insert after YTM's caller check and before it reads the next field to build the network request.
    val networkSearchStartIndex = instructions.withIndex().first { (index, instruction) ->
        index > callerContextReadIndex && instruction.opcode == Opcode.IGET_OBJECT &&
                instruction.getReference<FieldReference>()?.definingClass == searchRequestClass.type
    }.index
    // Existing jumps to this instruction must also run the hook before YTM sends the request.
    handleSearchRequestMethod.addInstructionsAtControlFlowLabel(networkSearchStartIndex, """
        invoke-static { p1 }, $SEARCH_PATCH_CLASS->handleSearch($SEARCH_REQUEST)Z
        move-result t0
        if-eqz t0, :native_search
        return-void
        :native_search
        nop
    """)
    // Offline Library searches can bypass the online hook entirely.
    // Start the deadline before either path and ignore callbacks arriving after completion.
    handleSearchRequestMethod.addInstructions(0, """
        invoke-static { p1 }, $SEARCH_PATCH_CLASS->onSearchRequest($SEARCH_REQUEST)V
    """)
    deliverSearchResultsMethod.addInstructions(0, """
        invoke-static { p0 }, $SEARCH_PATCH_CLASS->onSearchResult($SEARCH_REQUEST)Z
        move-result t0
        if-nez t0, :deliver_results
        return-void
        :deliver_results
        nop
    """)
}
