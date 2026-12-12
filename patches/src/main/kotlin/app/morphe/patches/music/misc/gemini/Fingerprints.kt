/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.gemini

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.Opcode

/** The caller passed to the onPlayFromSearch log holds the controller's package name. */
internal object PlayFromSearchFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("Ljava/lang/String;", "Landroid/os/Bundle;"),
    filters = listOf(
        fieldAccess(opcode = Opcode.IGET_OBJECT),
        string("MSC: onPlayFromSearch(). appPkg: '%s' query: '%s'", location = MatchAfterWithin(8))
    )
)

/** Finds the callback on the same media session that plays an encoded media ID. */
internal object PlayFromMediaIdFingerprint : Fingerprint(
    classFingerprint = PlayFromSearchFingerprint,
    returnType = "V",
    parameters = listOf("Ljava/lang/String;", "Landroid/os/Bundle;"),
    filters = listOf(string("MSC: onPlayFromMediaId(). appPkg: '%s' mediaId: '%s'"))
)
