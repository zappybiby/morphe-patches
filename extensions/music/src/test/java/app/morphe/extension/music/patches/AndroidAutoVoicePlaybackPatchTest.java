/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.extension.music.patches;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import static app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory.ALBUMS;
import static app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory.PLAYLISTS;
import static app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory.SONGS;
import static app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory.TOP_RESULT;
import static app.morphe.extension.music.patches.AndroidAutoVoicePlaybackPatch.VoiceMatch.MEDIA_TYPE;
import static app.morphe.extension.music.patches.AndroidAutoVoicePlaybackPatch.VoiceMatch.NONE;
import static app.morphe.extension.music.patches.AndroidAutoVoicePlaybackPatch.VoiceMatch.TOP_TITLE_AND_DETAIL;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.music.patches.AndroidAutoVoicePlaybackPatch.VoiceSearch;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.NavigationEndpoint;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.WatchPlaylistEndpoint;

public class AndroidAutoVoicePlaybackPatchTest {
    private static VoiceSearch search(String query) {
        return new VoiceSearch(query, null, "", "", "");
    }

    private static SearchResult song(String title, String artist) {
        return new SearchResult(title, "Song • " + artist, "", new byte[0], true, SONGS, true);
    }

    @Test
    public void featuredArtistsCanBeOmittedWithoutDroppingVersionOrArtist() {
        var getLucky = search("Get Lucky Daft Punk");
        String credits = "Daft Punk, Pharrell Williams & Nile Rodgers";
        assertEquals(TOP_TITLE_AND_DETAIL, getLucky.match(
                song("Get Lucky (feat. Pharrell Williams and Nile Rodgers)", credits)));
        assertEquals(NONE, getLucky.match(
                song("Get Lucky (Radio Edit - feat. Pharrell Williams and Nile Rodgers)", credits)));
        assertEquals(NONE, getLucky.match(song("Get Lucky (feat. Daft Punk)", "Another Artist")));

        var promiscuous = search("Promiscuous by Nelly Furtado");
        assertEquals(TOP_TITLE_AND_DETAIL, promiscuous.match(song("Promiscuous (feat. Timbaland)", "Nelly Furtado")));
        assertEquals(NONE, promiscuous.match(song("Promiscuous (Extended Mix) (feat. Timbaland)", "Nelly Furtado")));
    }

    @Test
    public void topResultKeepsItsMediaTypeAndDisplayHeading() {
        var song = song("Hello", "Adele");
        var single = new SearchResult("Hello", "Single • Adele", "", new byte[0], false, ALBUMS, false);
        assertEquals(TOP_RESULT, song.section());
        assertEquals(ALBUMS, single.section());
        var query = search("Hello Adele on Morphe Music");
        assertTrue(query.match(song).compareTo(query.match(single)) > 0);
        assertEquals(MEDIA_TYPE, search("the album Hello by Adele").match(single));
        assertEquals(NONE, search("the album Hello by Adele").match(song));
    }

    @Test
    public void playlistAliasesRespectAnExplicitSongOrArtist() {
        assertTrue(search("Liked Songs on Morphe Music").matchesPlaylist("liked songs", "liked music"));
        assertFalse(new VoiceSearch("", SONGS, "Liked Songs", "", "").matchesPlaylist("liked songs"));
        var byArtist = new VoiceSearch("Supermix", null, "", "Trout", "");
        assertFalse(byArtist.matchesPlaylist("supermix"));
        assertEquals(NONE, byArtist.match(song("Supermix", "Another Artist")));
    }

    @Test
    public void libraryPlaylistNeedsTheWholeTitle() {
        assertTrue(search("Copper Lantern").matchesPlaylistTitle("Copper Lantern"));
        assertTrue(search("the playlist Copper Lantern on Morphe Music").matchesPlaylistTitle("Copper Lantern"));
        assertTrue(search("2000s Pop Hits").matchesPlaylistTitle("2000s Pop Hits"));
        assertFalse(search("Copper Lane").matchesPlaylistTitle("Copper Lantern"));
        assertFalse(search("Copper Lantern").matchesPlaylistTitle("Top Songs - Copper Lantern"));
        assertFalse(search("the artist Copper Lantern").matchesPlaylistTitle("Copper Lantern"));
    }

    @Test
    public void supermixNeedsAGeneratedPlaylist() {
        var unrelated = List.of(song("SUPERMIX", "Trout"), playlist("PLpublic"));
        for (String query : List.of("Supermix", "My Super Mix")) {
            var result = new CompletableFuture<String>();
            search(query).resolve(unrelated, result);
            assertTrue(result.isDone());
            assertNull(result.join());
        }
        assertFalse(playlist("PLpublic").isMix());
        assertTrue(playlist("RDTMAK5uy_example").isMix());
        assertEquals(TOP_TITLE_AND_DETAIL, search("Supermix by Trout").match(unrelated.get(0)));
    }

    private static SearchResult playlist(String id) {
        var command = NavigationEndpoint.newBuilder()
                .setWatchPlaylistEndpoint(WatchPlaylistEndpoint.newBuilder().setPlaylistId(id)).build();
        return new SearchResult("My Supermix", "", "", command.toByteArray(), false, PLAYLISTS, true);
    }
}
