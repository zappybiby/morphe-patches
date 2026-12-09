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
private const val PLAYBACK_CALLER =
    $$"Lapp/morphe/extension/music/patches/AndroidAutoVoicePlaybackPatch$PlaybackCaller;"

/** Uses the Android Auto catalog client to play voice search results that Gemini sends to YTM. */
@Suppress("unused")
val androidAutoVoicePlaybackPatch = patch(
    name = "Android Auto Gemini voice playback",
    description = "Plays songs, albums, and playlists requested through Gemini in Android Auto.",
    default = false,
) {
    dependsOn(androidAutoPatch)

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    extendWith("extensions/music-android-auto-voice.mpe")

    execute {
        hookVoicePlayback()
    }
}

/**
 * Passes YTM's resolved caller to the extension during onPlayFromSearch.
 * Exposes the native media ID callback so the extension can start playback after the search.
 */
private fun hookVoicePlayback() {
    val search = PlayFromSearchFingerprint.method
    val (resolveSearchCaller, searchCallerResult, readCallerPackage) = PlayFromSearchFingerprint.instructionMatches
    val callerResolver = resolveSearchCaller.getMethodCalled()
    val callerType = callerResolver.returnType
    val callerField = readCallerPackage.fieldReference
    check(callerField.definingClass == callerType)

    val packageNameField = mediaBrowserPackageNameFingerprint(callerField.type)
        .instructionMatches.first().fieldReference
    mutableClassDefBy(callerType).addPatchInterface(
        PLAYBACK_CALLER, "patch_packageName", """
            iget-object v0, p0, $callerField
            iget-object v0, v0, $packageNameField
            return-object v0
        """
    )

    val (searchCallerRegister) = searchCallerResult.instruction.registersUsed
    val (packageRegister, packageOwnerRegister) = readCallerPackage.instruction.registersUsed
    check(packageOwnerRegister == searchCallerRegister && packageRegister != searchCallerRegister)

    mutableClassDefBy(search.definingClass).addPatchInterface(
        VOICE_PLAYBACK, "patch_playSearchResult", PlayFromMediaIdFingerprint.method,
    )

    // Use the package field's destination register before the original field read fills it.
    search.addInstructions(readCallerPackage.index, """
        invoke-static { p0, p1, p2, v$searchCallerRegister }, $EXTENSION_CLASS->playFromSearch(${VOICE_PLAYBACK}Ljava/lang/String;Landroid/os/Bundle;$PLAYBACK_CALLER)Z
        move-result v$packageRegister
        if-eqz v$packageRegister, :native_search
        return-void
        :native_search
        nop
    """)
}
