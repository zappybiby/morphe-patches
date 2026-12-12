/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.androidauto

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.addPatchInterface
import app.morphe.patcher.util.registersUsed
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/music/patches/AndroidAutoVoicePlaybackPatch;"
private const val VOICE_PLAYBACK =
    $$"Lapp/morphe/extension/music/patches/AndroidAutoVoicePlaybackPatch$VoicePlayback;"

/** Uses the Android Auto catalog client to play voice search results that Gemini sends to YTM. */
@Suppress("unused")
val androidAutoVoicePlaybackPatch = patch(
    name = "Android Auto Gemini Support",
    description = "Select this app in Android Auto, then ask Gemini to \"play ... on Morphe Music\". Experimental.",
    default = false,
) {
    dependsOn(androidAutoPatch)

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        val search = PlayFromSearchFingerprint.method
        val caller = PlayFromSearchFingerprint.instructionMatches.first()
        val (callerRegister) = caller.instruction.registersUsed
        val packageName = mediaBrowserPackageNameFingerprint(caller.fieldReference.type)
            .instructionMatches.first().fieldReference

        mutableClassDefBy(search.definingClass).addPatchInterface(
            VOICE_PLAYBACK, "patch_playSearchResult", PlayFromMediaIdFingerprint.method,
        )

        // YTM has resolved the caller but has not yet modified the search extras.
        search.addInstructions(caller.index + 1, """
            iget-object t0, v$callerRegister, $packageName
            invoke-static { p0, p1, p2, t0 }, $EXTENSION_CLASS->playFromSearch(${VOICE_PLAYBACK}Ljava/lang/String;Landroid/os/Bundle;Ljava/lang/String;)Z
            move-result t0
            if-eqz t0, :native_search
            return-void
            :native_search
            nop
        """)
    }
}
