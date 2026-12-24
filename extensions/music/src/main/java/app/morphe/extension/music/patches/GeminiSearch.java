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

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.music.shared.metadata.MetadataRules;
import app.morphe.extension.shared.ResourceUtils;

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
     * A request can omit a guest credit. Other text in parentheses can identify
     * a different recording, such as a live performance.
     */
    private static final Pattern FEATURED_ARTISTS = Pattern.compile(
            " \\((?:feat\\.|with) ([^()]+)\\)$", Pattern.CASE_INSENSITIVE);

    private static final Set<String> CREDIT_WORDS = Set.of("", "by", "and", "de", "por", "y", "feat", "ft");
    private static final Set<String> REMIX_WORDS = Set.of(
            "remix", "slowed", "reverb", "sped", "nightcore", "hardtekk", "hardstyle");
    private static final Set<String> REMIX_STYLES = Set.of("nightcore", "hardtekk", "hardstyle");
    private static final Set<String> VIDEO_LABELS = Set.of(
            "lyrics", "lyric", "letra", "official", "oficial", "music", "video", "audio", "hd", "hq", "4k", "x");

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
                // If Gemini supplied an artist, even an exact title could be a cover.
                if (artist.isEmpty() && result.topResult() && matchesText(result.title())) {
                    searchLibrary = false;
                } else if (album.isEmpty() && switch (result.category()) {
                    case SONGS, VIDEOS, EPISODES -> true;
                    // A full album can start with a different track. Singles and EPs share this category.
                    case ALBUMS -> result.subtitle().startsWith(ResourceUtils.getString("album_label") + " • ");
                    default -> false;
                }) {
                    bestMediaId = findRecordingMediaId(results, result, bestMediaId);
                }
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

    /**
     * Gemini can put the artist before or after the title. A {@link LinkedHashSet} ignores
     * order when comparing sets but preserves it when checking for missing spaces.
     */
    private static Set<String> recordingWords(String text) {
        // Some artists spell an "s" with a dollar sign, which catalog normalization would discard.
        String normalized = MetadataRules.normalizeForCatalog(text.replace('$', 's'), false)
                .replace("hard tekk", "hardtekk").replace("remix of ", "remix ").replace("version of ", "")
                .replace("reverbed", "reverb").replace("s l o w e d", "slowed").replace("r e v e r b", "reverb");
        Set<String> words = new LinkedHashSet<>(Arrays.asList(normalized.split(" ")));
        words.removeAll(CREDIT_WORDS);
        if (words.remove("hardtek")) words.add("hardtekk");
        return words;
    }

    private static boolean matchesRecordingWords(Set<String> requested, Set<String> candidate) {
        if (requested.size() == candidate.size()) return requested.equals(candidate);
        if (Math.abs(requested.size() - candidate.size()) != 1) return false;

        // If Gemini split or joined a word, removing the common words leaves three.
        // One must equal the other two joined in their original order.
        Set<String> missing = new LinkedHashSet<>(requested);
        missing.removeAll(candidate);
        Set<String> extra = new LinkedHashSet<>(candidate);
        extra.removeAll(requested);
        return missing.size() + extra.size() == 3 && String.join("", missing).equals(String.join("", extra));
    }

    private static boolean matchesArtistCredit(Set<String> requested, Set<String> title, String subtitle) {
        // The artist's position in the subtitle varies. Check each field separately so the
        // duration and play count don't become part of the credit.
        for (String detail : subtitle.split(" • ")) {
            Set<String> credit = recordingWords(detail);
            credit.addAll(title);
            if (matchesRecordingWords(requested, credit)) return true;
            if (!detail.contains(" & ")) continue;
            for (String name : detail.split(" & ")) {
                Set<String> artist = recordingWords(name);
                artist.addAll(title);
                if (matchesRecordingWords(requested, artist)) return true;
            }
        }
        return false;
    }

    /**
     * A remix may credit only the remixer. The caller has already checked that the title
     * contains the requested version. This check can remove version words from {@code title}.
     */
    private static boolean matchesRemix(Set<String> requested, Set<String> version, Set<String> title,
                                        boolean video, List<SearchResult> results) {
        // A speed match alone can pick a style the listener didn't request.
        boolean requestedStyle = false;
        for (String style : REMIX_STYLES) {
            if (!title.contains(style)) continue;
            if (!version.contains(style)) return false;
            requestedStyle = true;
        }

        // A short song name can occur by chance in a longer video title. If only one word
        // identifies the song, require it and the version to appear together.
        if (video && title.containsAll(requested)) {
            return requested.size() - version.size() > 1
                    || String.join(" ", title).contains(String.join(" ", requested));
        }
        // With only "remix" to distinguish versions, don't accept a partial title match.
        if (version.contains("remix")) return false;

        // "Sped up" and "super slowed" include extra words that belong to the speed label.
        if (title.contains("sped")) title.remove("up");
        if (title.contains("slowed")) {
            title.remove("super");
            title.remove("ultra");
        }
        title.removeAll(REMIX_WORDS);
        if (title.isEmpty() || !requested.containsAll(title)) return false;
        if (title.size() >= 2) return true;
        if (!requestedStyle) return false;

        // Many songs can share a short title. For a single word, require a song or video
        // whose artist credit accounts for the rest of the request.
        for (SearchResult result : results) {
            if (result.category() != ResultCategory.SONGS && result.category() != ResultCategory.VIDEOS) continue;
            Set<String> original = recordingWords(MetadataRules.removeBracketedText(result.title()));
            if (!title.equals(original)) continue;
            original.addAll(version);
            if (matchesArtistCredit(requested, original, result.subtitle())) return true;
        }
        return false;
    }

    private static boolean sameSongArtist(SearchResult first, SearchResult result) {
        if (result.category() != ResultCategory.SONGS) return false;
        if (first.category() != ResultCategory.SONGS && first.category() != ResultCategory.VIDEOS) return false;
        // The artist follows the type label in a song row. A video can omit that label.
        String[] details = result.subtitle().split(" • ");
        return details.length > 1 && matchesDetail(details[1], first.subtitle().split(" • "));
    }

    /**
     * Compares the words in the request with each recording's title and artist credit.
     * If those words don't identify a recording, keep the playable ID already found for {@code first}.
     */
    private String findRecordingMediaId(List<SearchResult> results, SearchResult first, String fallback) {
        String query = hasNameFromExtras ? text : SPOKEN_MORPHE_SUFFIX.matcher(text).replaceFirst("");
        Set<String> requested = recordingWords(query + " " + artist);
        Set<String> version = new HashSet<>(requested);
        version.retainAll(REMIX_WORDS);
        // A title can name the style or speed without using the word "remix".
        if (version.size() > 1 && version.remove("remix")) requested.remove("remix");
        if (requested.size() < 2 || version.containsAll(requested)) return fallback;

        String creditedVideo = null;
        String alternative = null;
        for (SearchResult result : results) {
            boolean video = result.category() == ResultCategory.VIDEOS;
            if (!video && result.category() != ResultCategory.SONGS) continue;
            Set<String> title = recordingWords(result.title());
            boolean requestedVersion = !version.isEmpty() && title.containsAll(version);
            // A mashup can contain every requested word across two titles separated by "x".
            // In that case, keep checking before accepting the first result.
            if (result == first && requestedVersion && !title.contains("x")
                    && recordingWords(result.title() + " " + result.subtitle()).containsAll(requested)) return fallback;

            boolean official = video && (title.contains("official") || title.contains("oficial"));
            // A video label can also be part of the title. Keep it if the listener said it.
            if (video) title.removeIf(word -> VIDEO_LABELS.contains(word) && !requested.contains(word));
            if (title.isEmpty()) continue;

            boolean sameTitle = matchesRecordingWords(requested, title);
            if (sameTitle && result == first) return fallback;
            if (official && !requested.contains("remastered")) title.remove("remastered");
            // A live recording can come first. Prefer the exact song title when the artist also matches.
            if (sameTitle && (requestedVersion || sameSongArtist(first, result))
                    || matchesArtistCredit(requested, title, result.subtitle())) {
                String mediaId = result.mediaId();
                if (mediaId == null) continue;
                if (result == first || !video || official || requestedVersion) return mediaId;
                // A clip can have the same credits as the full song. Keep looking for a song or official video.
                if (creditedVideo == null) creditedVideo = mediaId;
                continue;
            }

            if (creditedVideo != null || alternative != null) continue;

            // When a video credits the uploader, the title may be the only place that names the artist.
            if ((video && sameTitle) || (requestedVersion && matchesRemix(requested, version, title, video, results))) {
                alternative = result.mediaId();
                continue;
            }

            var featured = FEATURED_ARTISTS.matcher(result.title());
            if (featured.find() && matchesArtistCredit(requested,
                    recordingWords(result.title().substring(0, featured.start())), result.subtitle())) {
                alternative = result.mediaId();
            }
        }
        if (creditedVideo != null) return creditedVideo;
        if (alternative != null) return alternative;

        // Playback starts at the first track of a release, so try individual songs and videos first.
        // The localized subtitle identifies singles. For an EP, also require the requested version in the title.
        for (SearchResult result : results) {
            if (result.category() != ResultCategory.ALBUMS) continue;
            Set<String> title = recordingWords(result.title());
            boolean remix = !version.isEmpty() && title.containsAll(version);
            String subtitle = result.subtitle();
            if (!subtitle.startsWith(ResourceUtils.getString("single_label") + " • ")
                    && !(remix && subtitle.startsWith(ResourceUtils.getString("ep_label") + " • "))) continue;
            boolean matches = matchesArtistCredit(requested, title, subtitle);
            if (!matches && remix) {
                matches = matchesRecordingWords(requested, title)
                        || matchesRemix(requested, version, title, false, results);
            }
            if (!matches) continue;
            String mediaId = result.mediaId();
            if (mediaId != null) return mediaId;
        }
        return fallback;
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
