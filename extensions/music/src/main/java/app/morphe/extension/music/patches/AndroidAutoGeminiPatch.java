/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoPatch.BACKGROUND_EXECUTOR;
import static app.morphe.extension.music.patches.AndroidAutoPatch.createPlaylistMediaId;
import static app.morphe.extension.music.patches.AndroidAutoPatch.findLibraryPlaylist;
import static app.morphe.extension.music.patches.AndroidAutoPatch.isAndroidAutoConnected;
import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.getPhoneSearchClient;
import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.searchCatalog;

import android.os.Bundle;
import android.provider.MediaStore;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.AndroidAutoSearchPatch.PhoneSearchClient;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * In Android Auto, YouTube Music can limit Gemini's voice searches to podcasts.
 * Search the catalog and Library for music, then let YouTube Music play the selected result.
 */
@SuppressWarnings("unused")
public final class AndroidAutoGeminiPatch {
    /** Uses the same playback method as tapping a search result in Android Auto. */
    public interface VoicePlayback {
        void patch_playSearchResult(String mediaId, @Nullable Bundle extras);
    }

    private static final String GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox";
    // YouTube Music uses the same ID for each account's Liked Music playlist.
    private static final String LIKED_MUSIC_PLAYLIST_ID = "LM";
    private static final String ANY_MEDIA_TYPE = "vnd.android.cursor.item/*";
    // Gemini sometimes includes "on Morphe Music" in the search and spells Morphe as it sounds.
    private static final Pattern SPOKEN_MORPHE_SUFFIX = Pattern.compile(
            " (?:on )?(?:(?:yt )?music )?mor(?:ph?|[bf])[ey]?(?: (?:yt )?music)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FEATURED_ARTISTS = Pattern.compile(" \\(feat\\. ([^()]+)\\)$", Pattern.CASE_INSENSITIVE);

    @Nullable
    private static CompletableFuture<String> pendingSearch;

    private AndroidAutoGeminiPatch() {}

    /**
     * The Google app sends this request after Gemini has chosen a music player.
     * @return true if the patch took over the search, even if it later finds no match.
     */
    @MainThread
    public static boolean playFromSearch(VoicePlayback playback, @Nullable String query,
                                         @Nullable Bundle extras, @Nullable String callerPackage) {
        if (!GOOGLE_APP_PACKAGE.equals(callerPackage) || !isAndroidAutoConnected()) return false;

        try {
            // Cancel the previous search even if YouTube Music will handle this request itself.
            if (pendingSearch != null) {
                pendingSearch.cancel(false);
                pendingSearch = null;
            }
            VoiceSearch search = VoiceSearch.from(query, extras == null ? Bundle.EMPTY : extras);
            if (search == null || search.query().isEmpty()) return false;

            if (search.matchesPlaylist("liked songs", "liked music")) {
                String mediaId = createPlaylistMediaId(LIKED_MUSIC_PLAYLIST_ID);
                if (mediaId != null) playback.patch_playSearchResult(mediaId, extras);
                return true;
            }

            PhoneSearchClient client = getPhoneSearchClient();
            if (client == null) return false;

            Bundle playbackExtras = extras == null ? null : new Bundle(extras);
            var result = new CompletableFuture<String>();
            pendingSearch = result;
            // The same timeout covers the catalog search and all pages of the Library.
            var deadline = new AndroidAutoDeadline(true, () -> result.cancel(false));
            deadline.start();
            result.whenCompleteAsync((mediaId, error) -> {
                deadline.cancel();
                // Another request may have arrived while this result waited for the main thread.
                if (pendingSearch != result) return;
                pendingSearch = null;
                if (result.isCancelled()) return;
                if (error != null) Logger.printException(() -> "Could not resolve Gemini search", error);
                // Discard late results if YouTube Music restarted its service or Android Auto disconnected.
                if (mediaId == null || client != getPhoneSearchClient() || !isAndroidAutoConnected()) return;
                try {
                    playback.patch_playSearchResult(mediaId, playbackExtras);
                } catch (Exception ex) {
                    Logger.printException(() -> "Could not play Gemini search result", ex);
                }
            }, Utils::runOnMainThread);
            BACKGROUND_EXECUTOR.execute(() -> searchCatalog(client, search.query(), result,
                    items -> search.resolve(items, result)));
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "Could not handle Gemini search", ex);
            return false;
        }
    }

    /** Ordered from weakest to strongest. A spoken type such as "album" takes priority over the top result. */
    private enum VoiceMatch { NONE, TITLE, TOP_TITLE, TITLE_AND_DETAIL, TOP_TITLE_AND_DETAIL, MEDIA_TYPE }

    private record VoiceSearch(String query, @Nullable ResultCategory category, String requestedName,
                               String artist, String album) {
        /**
         * Gemini can send just the spoken words or supply the title, artist and album separately.
         * @return null to let YouTube Music handle an unsupported media type.
         */
        @Nullable
        static VoiceSearch from(@Nullable String query, Bundle extras) {
            String rawQuery = query == null ? "" : query.trim();
            String title = extras.getString(MediaStore.EXTRA_MEDIA_TITLE, "").trim();
            String artist = extras.getString(MediaStore.EXTRA_MEDIA_ARTIST, "").trim();
            String album = extras.getString(MediaStore.EXTRA_MEDIA_ALBUM, "").trim();
            String playlist = extras.getString(MediaStore.EXTRA_MEDIA_PLAYLIST, "").trim();
            String focus = extras.getString(MediaStore.EXTRA_MEDIA_FOCUS, "");
            if (focus.isEmpty() || ANY_MEDIA_TYPE.equals(focus)) {
                if (!title.isEmpty()) focus = MediaStore.Audio.Media.ENTRY_CONTENT_TYPE;
                else if (!playlist.isEmpty()) focus = MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE;
                else if (!album.isEmpty()) focus = MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE;
                // With a song title in the query, the artist helps identify the song.
                else if (!artist.isEmpty() && rawQuery.isEmpty()) focus = MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE;
                else return new VoiceSearch(rawQuery, null, "", artist, "");
            }
            return switch (focus) {
                case MediaStore.Audio.Media.ENTRY_CONTENT_TYPE ->
                        new VoiceSearch(rawQuery, ResultCategory.SONGS, title, artist, album);
                case MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE ->
                        new VoiceSearch(rawQuery, ResultCategory.ALBUMS, album, artist, "");
                case MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE ->
                        new VoiceSearch(rawQuery, ResultCategory.ARTISTS, artist, "", "");
                case MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE ->
                        new VoiceSearch(rawQuery, ResultCategory.PLAYLISTS, playlist, "", "");
                default -> null;
            };
        }

        VoiceSearch {
            if (!requestedName.isEmpty()) query = (requestedName + " " + artist + " " + album).trim();
        }

        boolean matchesPlaylist(String... names) {
            if (!artist.isEmpty() || (category != null && category != ResultCategory.PLAYLISTS)) return false;
            for (String alias : names) if (matchesText(alias)) return true;
            return false;
        }

        /**
         * Keep YouTube Music's order when two playable results match equally well.
         * If they are different types, such as a song and an album, avoid guessing which one to play.
         */
        private void resolve(List<SearchResult> results, CompletableFuture<String> playback) {
            // A public playlist can also be called "My Supermix". Only play the mix made for this account.
            if (matchesPlaylist("supermix", "super mix", "my supermix", "my super mix")) {
                playback.complete(results.stream()
                        .filter(item -> item.title().equalsIgnoreCase("My Supermix") && item.isMix())
                        .findFirst()
                        .map(SearchResult::mediaId)
                        .orElse(null));
                return;
            }

            VoiceMatch best = VoiceMatch.NONE;
            ResultCategory matchedCategory = null;
            String mediaId = null;
            for (SearchResult result : results) {
                VoiceMatch match = match(result);
                if (match == VoiceMatch.NONE || match.compareTo(best) < 0) continue;
                String candidate = result.mediaId();
                if (candidate == null) continue;
                if (match != best) {
                    best = match;
                    matchedCategory = result.category();
                    mediaId = candidate;
                } else if (matchedCategory != result.category()) {
                    mediaId = null;
                }
            }
            // Gemini can omit "playlist". A saved playlist can be a better match than a song outside the top results.
            final boolean checkLibrary = category == ResultCategory.PLAYLISTS
                    || (category == null && best.compareTo(VoiceMatch.TOP_TITLE) < 0);
            if (artist.isEmpty() && checkLibrary) {
                findLibraryPlaylist(this::matchesPlaylistTitle, playback, mediaId);
            } else {
                playback.complete(mediaId);
            }
        }

        private boolean matchesPlaylistTitle(String title) {
            if (!requestedName.isEmpty()) return requestedName.equalsIgnoreCase(title);
            return matchQuery(title, "playlist", VoiceMatch.TITLE) != VoiceMatch.NONE;
        }

        private VoiceMatch match(SearchResult result) {
            if (category != null && category != result.category()) return VoiceMatch.NONE;
            String kind = switch (result.category()) {
                case SONGS -> "song";
                case ALBUMS -> "album";
                case ARTISTS -> "artist";
                case PLAYLISTS -> "playlist";
                case PODCASTS -> "podcast";
                case EPISODES -> "episode";
                default -> "";
            };
            if (kind.isEmpty()) return VoiceMatch.NONE;
            String title = result.title();
            String subtitle = result.subtitle();
            VoiceMatch exact = matchTitle(result, kind, title, subtitle);
            if (exact != VoiceMatch.NONE || result.category() != ResultCategory.SONGS) return exact;

            // Only omit a trailing featured credit. Keep version names such as "Radio Edit".
            var credit = FEATURED_ARTISTS.matcher(title);
            if (!credit.find()) return VoiceMatch.NONE;
            String artists = credit.group(1).replace(" and ", " & ");
            return matchTitle(result, kind, title.substring(0, credit.start()),
                    subtitle.replace(", " + artists, "").replace(" & " + artists, ""));
        }

        private VoiceMatch matchTitle(SearchResult result, String kind, String title, String subtitle) {
            final int remaining = query.length() - title.length();
            if (remaining < 0) return VoiceMatch.NONE;
            final boolean hasName = !requestedName.isEmpty();
            if (hasName && !requestedName.equalsIgnoreCase(title)) return VoiceMatch.NONE;
            boolean artistMatches = artist.isEmpty()
                    || (result.category() == ResultCategory.ARTISTS && artist.equalsIgnoreCase(title));
            boolean albumMatches = album.isEmpty();
            VoiceMatch titleMatch = result.topResult() ? VoiceMatch.TOP_TITLE : VoiceMatch.TITLE;
            VoiceMatch detailMatch = result.topResult() ? VoiceMatch.TOP_TITLE_AND_DETAIL : VoiceMatch.TITLE_AND_DETAIL;
            VoiceMatch match = hasName ? titleMatch : matchQuery(title, kind, titleMatch);
            // YouTube Music lists the artist and album in the subtitle. Check any details Gemini supplied.
            for (String entry : subtitle.split(" • ")) {
                String detail = entry.trim();
                artistMatches |= artist.equalsIgnoreCase(detail);
                albumMatches |= album.equalsIgnoreCase(detail);
                if (hasName || match == VoiceMatch.MEDIA_TYPE) continue;
                if (detail.isEmpty() || detail.length() + 1 > remaining) continue;
                VoiceMatch joined = matchQuery(title + " " + detail, kind, detailMatch);
                VoiceMatch by = matchQuery(title + " by " + detail, kind, detailMatch);
                if (joined.compareTo(match) > 0) match = joined;
                if (by.compareTo(match) > 0) match = by;
            }
            return artistMatches && albumMatches ? match : VoiceMatch.NONE;
        }

        private VoiceMatch matchQuery(String text, String kind, VoiceMatch exact) {
            if (matchesText(kind + " " + text) || matchesText("the " + kind + " " + text)
                    || matchesText(text + " " + kind)) return VoiceMatch.MEDIA_TYPE;
            return matchesText(text) ? exact : VoiceMatch.NONE;
        }

        /** Ignore a trailing app name only after the full search text matches. */
        private boolean matchesText(String text) {
            if (!query.regionMatches(true, 0, text, 0, text.length())) return false;
            return text.length() == query.length()
                    || SPOKEN_MORPHE_SUFFIX.matcher(query).region(text.length(), query.length()).matches();
        }
    }
}
