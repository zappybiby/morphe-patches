/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3852
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.mediabrowser

import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.addPatchInterface

private const val PHONE_SEARCH_CLIENT =
    $$"Lapp/morphe/extension/music/patches/MusicBrowser$PhoneSearchClient;"
private const val PHONE_SEARCH_RESPONSE =
    $$"Lapp/morphe/extension/music/patches/MusicBrowser$PhoneSearchResponse;"

/** Reuses YTM's catalog and uploads search with its normal policy and a cancellable result. */
internal fun patchPhoneSearchClient() {
    val createRequest = CreatePhoneSearchRequestFingerprint.originalMethod
    val clientClass = mutableClassDefBy(createRequest.definingClass)
    val (_, sender, policy, _, submit) = PhoneSearchSubmissionFingerprint.instructionMatches
    val (converter, search) = phoneSearchFutureFingerprint(submit.methodReference.definingClass).instructionMatches
    val (_, query, _, params, searchType) = PhoneSearchRequestFingerprint.instructionMatches
    val (_, catalog, _, uploads) = SearchRequestTypeFingerprint.instructionMatches

    clientClass.addPatchInterface(
        PHONE_SEARCH_CLIENT,
        "patch_search",
        """
            invoke-virtual { p0 }, $createRequest
            move-result-object v1
            iput-object p1, v1, ${query.fieldReference}
            iput-object p3, v1, ${params.fieldReference}
            if-eqz p2, :catalog
            sget-object v0, ${uploads.fieldReference}
            goto :search_type
            :catalog
            sget-object v0, ${catalog.fieldReference}
            :search_type
            iput-object v0, v1, ${searchType.fieldReference}
            invoke-virtual { p0 }, ${policy.methodReference}
            move-result-object v4
            iget-object v0, p0, ${sender.fieldReference}
            sget-object v2, ${converter.fieldReference}
            move-object v3, p4
            invoke-virtual/range { v0 .. v4 }, ${search.methodReference}
            move-result-object v0
            return-object v0
        """
    )

    val constructor = decodeSearchResponseFingerprint(sender.fieldReference.type)
        .instructionMatches.single().methodReference
    val responseClass = mutableClassDefBy(constructor.definingClass)
    val responseType = constructor.parameterTypes.single().toString()
    val responseMessageField = responseClass.instanceFields.single { it.type == responseType }
    responseClass.addPatchInterface(PHONE_SEARCH_RESPONSE, "patch_getResponse", responseMessageField)
    hookMusicBrowserServiceDependency(
        clientClass.type, PHONE_SEARCH_CLIENT,
        "$EXTENSION_CLASS->setPhoneSearchClient($PHONE_SEARCH_CLIENT)V",
    )
}
