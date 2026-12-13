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
    "Lapp/morphe/extension/music/patches/AndroidAutoGeminiPatch;"
private const val VOICE_PLAYBACK =
    $$"Lapp/morphe/extension/music/patches/AndroidAutoGeminiPatch$VoicePlayback;"

@Suppress("unused")
val androidAutoGeminiPatch = patch(
    name = "Gemini Android Auto workaround",
    description = "Lets Gemini play music by voice when this app is selected in Android Auto.",
) {
    dependsOn(androidAutoPatch)

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        val search = PlayFromSearchFingerprint.method
        val caller = PlayFromSearchFingerprint.instructionMatches.first()
        val (callerRegister) = caller.instruction.registersUsed
        val packageNameField = mediaBrowserPackageNameFingerprint(caller.fieldReference.type)
            .instructionMatches.single().fieldReference

        mutableClassDefBy(search.definingClass).addPatchInterface(
            VOICE_PLAYBACK, "patch_playSearchResult", PlayFromMediaIdFingerprint.method,
        )

        // Read the caller's package name here, before YouTube Music changes the search details.
        search.addInstructions(caller.index + 1, """
            iget-object t0, v$callerRegister, $packageNameField
            invoke-static { p0, p1, p2, t0 }, $EXTENSION_CLASS->playFromSearch(${VOICE_PLAYBACK}Ljava/lang/String;Landroid/os/Bundle;Ljava/lang/String;)Z
            move-result t0
            if-eqz t0, :native_search
            return-void
            :native_search
            nop
        """)
    }
}
