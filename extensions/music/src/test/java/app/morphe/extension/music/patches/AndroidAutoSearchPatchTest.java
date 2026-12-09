/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.matchesSongTitle;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;

public class AndroidAutoSearchPatchTest {
    private final SearchResult song = new SearchResult("Beat It", "Song • Michael Jackson", "",
            new byte[0], false, ResultCategory.SONGS, false);

    @Test
    public void acceptsAppNameAfterMatchingTitleAndArtist() {
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson Morph"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson Morphe"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson Morb"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson Morpe"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson MORF"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson Morphe Music"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson Music Morphe"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson on YT Music Morpe"));
        assertTrue(matchesSongTitle(song, "Beat It Michael Jackson"));
        assertFalse(matchesSongTitle(song, "Beat It Cover Artist Morpe"));
        assertFalse(matchesSongTitle(song, "Beat It Morpe"));
        assertFalse(matchesSongTitle(song, "Beat It Michael Jackson Music"));
        assertFalse(matchesSongTitle(song, "Beat It Michael Jackson Morpheus"));
        assertFalse(matchesSongTitle(song, "Beat It Michael Jackson Remix"));
    }

    @Test
    public void preservesMusicAtTheEndOfTheArtistName() {
        SearchResult track = new SearchResult("Track", "Song • House Music", "",
                new byte[0], false, ResultCategory.SONGS, false);
        assertTrue(matchesSongTitle(track, "Track House Music Morphe"));
        assertFalse(matchesSongTitle(track, "Track House Morphe Music"));
    }
}
