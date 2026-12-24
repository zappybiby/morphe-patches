/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/6601
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoPatch.findLibraryPlaylist;

import android.os.Bundle;
import android.provider.MediaStore;

import androidx.annotation.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;

/**
 * Gemini can send "[song] [artist]" as one query with a wildcard media type
 * and no title or artist extras.
 */
record GeminiSearch(String text, @Nullable ResultCategory requestedCategory, boolean hasNameFromExtras,
                    String artist, String album) {
    private static final String ANY_MEDIA_TYPE = "vnd.android.cursor.item/*";

    /**
     * Gemini sometimes spells "Morphe" as "Morph" or "Morf".
     */
    private static final Pattern SPOKEN_MORPHE_SUFFIX = Pattern.compile(
            " on (?:morphe?|morf)(?: music)?$", Pattern.CASE_INSENSITIVE);

    /**
     * Stripping all text in parentheses would let "[song]" match "[song] (Live)".
     */
    private static final Pattern FEATURED_ARTISTS = Pattern.compile(
            " \\(feat\\. ([^()]+)\\)$", Pattern.CASE_INSENSITIVE);

    private GeminiSearch(String query, @Nullable ResultCategory requestedCategory,
                         String nameFromExtras, String artist, String album) {
        this(nameFromExtras.isEmpty() ? query : nameFromExtras, requestedCategory,
                !nameFromExtras.isEmpty(), artist, album);
    }

    /**
     * When song and album names arrive together, {@link MediaStore#EXTRA_MEDIA_FOCUS} says which to play.
     *
     * @return null to leave unsupported requests to YouTube Music.
     */
    @SuppressWarnings("deprecation")
    @Nullable
    static GeminiSearch from(@Nullable String query, @Nullable Bundle extras) {
        if (extras == null) extras = Bundle.EMPTY;
        String rawQuery = query == null ? "" : query.trim();
        String title = extras.getString(MediaStore.EXTRA_MEDIA_TITLE, "").trim();
        String artist = extras.getString(MediaStore.EXTRA_MEDIA_ARTIST, "").trim();
        String album = extras.getString(MediaStore.EXTRA_MEDIA_ALBUM, "").trim();
        // YouTube Music reads playlist names from this deprecated extra.
        String playlist = extras.getString(MediaStore.EXTRA_MEDIA_PLAYLIST, "").trim();
        String mediaFocus = extras.getString(MediaStore.EXTRA_MEDIA_FOCUS, "");

        if (mediaFocus.isEmpty() || ANY_MEDIA_TYPE.equals(mediaFocus)) {
            if (!title.isEmpty()) {
                mediaFocus = MediaStore.Audio.Media.ENTRY_CONTENT_TYPE;
            } else if (!playlist.isEmpty()) {
                mediaFocus = MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE;
            } else if (!album.isEmpty()) {
                mediaFocus = MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE;
            } else if (!artist.isEmpty() && rawQuery.isEmpty()) {
                mediaFocus = MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE;
            } else {
                // The query can still be a song title when only the artist extra is set.
                return new GeminiSearch(rawQuery, null, "", artist, "");
            }
        }

        return switch (mediaFocus) {
            case MediaStore.Audio.Media.ENTRY_CONTENT_TYPE ->
                    new GeminiSearch(rawQuery, ResultCategory.SONGS, title, artist, album);
            case MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE ->
                    new GeminiSearch(rawQuery, ResultCategory.ALBUMS, album, artist, "");
            case MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE ->
                    new GeminiSearch(rawQuery, ResultCategory.ARTISTS, artist, "", "");
            case MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE ->
                    new GeminiSearch(rawQuery, ResultCategory.PLAYLISTS, playlist, "", "");
            default -> null;
        };
    }

    String searchQuery() {
        // The query may already include the artist and album.
        if (!hasNameFromExtras) return text;
        String query = text;
        if (!artist.isEmpty()) query += " " + artist;
        if (!album.isEmpty()) query += " " + album;
        return query;
    }

    private boolean hasOnlyQuery() {
        return requestedCategory == null && artist.isEmpty();
    }

    boolean matchesLikedMusic() {
        if (matchesPlaylistAlias("liked songs", "liked music")) return true;

        // "My" can be part of the saved playlist name.
        return !hasNameFromExtras && matchesPlaylistAlias("my liked songs", "my liked music");
    }

    private boolean matchesPlaylistAlias(String... names) {
        if (requestedCategory != ResultCategory.PLAYLISTS && !hasOnlyQuery()) return false;
        for (String alias : names) {
            if (matchesText(alias)) return true;
        }
        return false;
    }

    /**
     * Uses the first playable match in YouTube Music's search order.
     * Song requests and requests without a media type can fall back to the first playable result.
     * Completes {@code mediaIdFuture} with one playable ID or null.
     */
    void resolveMediaId(List<SearchResult> results, CompletableFuture<String> mediaIdFuture) {
        // Gemini transcribes "supermix" as one or two words.
        if (matchesPlaylistAlias("supermix", "super mix", "my supermix", "my super mix")) {
            mediaIdFuture.complete(findMixMediaId(results, item -> item.title().equalsIgnoreCase("My Supermix")));
            return;
        }

        boolean canPlaySong = requestedCategory == null || requestedCategory == ResultCategory.SONGS;
        boolean searchLibrary = requestedCategory == ResultCategory.PLAYLISTS;
        String bestMediaId = null;
        for (SearchResult result : results) {
            // Use the artist's radio command to avoid public playlists with the same name as the station.
            if (hasOnlyQuery() && result.category() == ResultCategory.ARTISTS
                    && matchesText(result.title() + " radio")) {
                String radioId = result.artistRadioMediaId();
                if (radioId != null) {
                    mediaIdFuture.complete(radioId);
                    return;
                }
            }

            if (!matchesRequest(result)) {
                // A request may name only the first of several artists.
                // Keep looking in case a later song matches the entire artist credit.
                if (bestMediaId == null && canPlaySong && matchesFirstArtist(result)) bestMediaId = result.mediaId();
                continue;
            }

            String candidateId = result.mediaId();
            if (candidateId == null) continue;
            bestMediaId = candidateId;
            searchLibrary = result.category() == ResultCategory.PLAYLISTS;
            break;
        }

        // A video may be the only playable copy of a song.
        if (bestMediaId == null && canPlaySong) {
            // A query without a media type or artist can also be the name of a saved playlist.
            searchLibrary = hasOnlyQuery();
            for (SearchResult result : results) {
                bestMediaId = result.mediaId();
                if (bestMediaId == null) continue;
                if (result.topResult() && matchesText(result.title())) searchLibrary = false;
                break;
            }
        }

        if (!searchLibrary) {
            mediaIdFuture.complete(bestMediaId);
            return;
        }

        // Private playlists can be missing from search. Keep the catalog result if the library has no match.
        findLibraryPlaylist(this::matchesPlaylistTitle, mediaIdFuture, bestMediaId);
    }

    @Nullable
    private static String findMixMediaId(List<SearchResult> results, Predicate<SearchResult> matches) {
        for (SearchResult result : results) {
            if (!matches.test(result) || !result.isMix()) continue;
            String mediaId = result.mediaId();
            if (mediaId != null) return mediaId;
        }
        return null;
    }

    private boolean matchesPlaylistTitle(String title) {
        // "Playlist" can be part of the saved name.
        return matchesText(title) || (!hasNameFromExtras && matchesMediaType(title, "playlist"));
    }

    private boolean matchesFirstArtist(SearchResult result) {
        if (result.category() != ResultCategory.SONGS) return false;
        String subtitle = result.subtitle();
        int separator = subtitle.indexOf(" & ");
        return separator > 0 && matchesTitle(result, "song", result.title(), subtitle.substring(0, separator));
    }

    private boolean matchesRequest(SearchResult result) {
        if (requestedCategory != null && requestedCategory != result.category()) return false;
        String mediaType = switch (result.category()) {
            case SONGS -> "song";
            case ALBUMS -> "album";
            case ARTISTS -> "artist";
            case PLAYLISTS -> "playlist";
            case PODCASTS -> "podcast";
            case EPISODES -> "episode";
            default -> "";
        };
        if (mediaType.isEmpty()) return false;

        String title = result.title();
        String subtitle = result.subtitle();
        if (matchesTitle(result, mediaType, title, subtitle)) return true;
        if (result.category() != ResultCategory.SONGS) return false;

        // The title can list guests with "and" while the artist credit uses "&".
        // When the request omits the guests, remove only the matching names from both fields.
        var featuredCredit = FEATURED_ARTISTS.matcher(title);
        if (!featuredCredit.find()) return false;
        String featuredArtists = featuredCredit.group(1).replace(" and ", " & ");
        String guestCreditPattern = "(?:, | & )" + Pattern.quote(featuredArtists) + "(?= • |$)";
        return matchesTitle(result, mediaType, title.substring(0, featuredCredit.start()),
                subtitle.replaceAll(guestCreditPattern, ""));
    }

    private boolean matchesTitle(SearchResult result, String mediaType, String title, String subtitle) {
        int remainingLength = text.length() - title.length();
        if (remainingLength < 0) return false;
        if (hasNameFromExtras && !matchesText(title)) return false;

        // The subtitle lists the type, artist and duration. Check the artist to avoid covers.
        String[] details = subtitle.split(" • ");
        boolean artistIsTitle = result.category() == ResultCategory.ARTISTS && artist.equalsIgnoreCase(title);
        if (!artistIsTitle && !matchesDetail(artist, details)) return false;
        if (!matchesDetail(album, details)) return false;
        if (hasNameFromExtras) return true;
        if (matchesMediaType(title, mediaType)) return true;

        // A title alone can match both a song and a public playlist. Let search order decide in that case.
        boolean song = result.category() == ResultCategory.SONGS;
        if ((requestedCategory != null || (song && !artist.isEmpty())) && matchesText(title)) return true;
        for (String entry : details) {
            String detail = entry.trim();
            if (detail.isEmpty() || detail.length() >= remainingLength) continue;

            // Gemini sometimes drops "by" from "[song] by [artist]".
            String withoutBy = title + " " + detail;
            String withBy = title + " by " + detail;
            if ((song || requestedCategory != null) && (matchesText(withoutBy) || matchesText(withBy))) return true;
            if (matchesMediaType(withoutBy, mediaType) || matchesMediaType(withBy, mediaType)) return true;
        }
        return false;
    }

    private static boolean matchesDetail(String requested, String[] details) {
        if (requested.isEmpty()) return true;
        for (String detail : details) {
            if (requested.equalsIgnoreCase(detail.trim())) return true;
        }
        return false;
    }

    private boolean matchesMediaType(String candidate, String mediaType) {
        return matchesText(mediaType + " " + candidate)
                || matchesText("the " + mediaType + " " + candidate)
                || matchesText(candidate + " " + mediaType);
    }

    private boolean matchesText(String candidate) {
        // The Google app can leave "on Morphe Music" at the end of the query.
        if (hasNameFromExtras || text.length() == candidate.length()) return text.equalsIgnoreCase(candidate);
        return text.regionMatches(true, 0, candidate, 0, candidate.length())
                && SPOKEN_MORPHE_SUFFIX.matcher(text).region(candidate.length(), text.length()).matches();
    }
}
