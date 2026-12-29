/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.shared

import app.morphe.patches.youtube.misc.playservice.is_21_49_or_greater
import app.morphe.util.insertLiteralOverride

/**
 * With an older cold config or none, YouTube sends the older related videos layout
 * and omits player_overlay_comment_teaser, so the landscape preview never finishes loading.
 */
internal fun overrideFullscreenOverlays(methodDescriptor: String) {
    overrideRelatedVideoOverlay(methodDescriptor)
    if (is_21_49_or_greater) {
        LandscapeFullscreenPivotFeatureFlagFingerprint.apply {
            clearMatch()
            method.insertLiteralOverride(instructionMatches.first().index, methodDescriptor)
        }
    }
}

/**
 * Overrides the feature flags of the modern related video overlay, which is broken
 * if the app is changed to show the related videos of an older layout.
 *
 * @param methodDescriptor Static extension method with a boolean parameter, which returns a boolean.
 */
internal fun overrideRelatedVideoOverlay(methodDescriptor: String) {
    listOf(
        ModernRelateVideoOverlayFingerprint,
        RelateVideoOverlayLayoutParamFingerprint
    ).forEach { fingerprint ->
        fingerprint.clearMatch()
        fingerprint.matchAll().forEach {
            it.method.insertLiteralOverride(
                it.instructionMatches.first().index,
                methodDescriptor
            )
        }
    }
}
