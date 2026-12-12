/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3852
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoPatch.BACKGROUND_EXECUTOR;
import static app.morphe.extension.music.patches.AndroidAutoPatch.createPlaylistMediaId;
import static app.morphe.extension.music.patches.AndroidAutoPatch.findLibraryPlaylist;
import static app.morphe.extension.music.patches.AndroidAutoPatch.isAndroidAutoConnected;
import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.getPhoneSearchClient;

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

/** Resolves Android Auto voice requests through YTM's phone catalog and native player. */
@SuppressWarnings("unused")
public final class AndroidAutoVoicePlaybackPatch {
    /** Bridge used to start native playback after a voice search resolves. */
    public interface VoicePlayback {
        /** Plays the media ID with the extras from the original search request. */
        void patch_playSearchResult(String mediaId, @Nullable Bundle extras);
    }

    private static final String GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox";
    // YTM resolves this playlist ID for the current account.
    private static final String LIKED_MUSIC_PLAYLIST_ID = "LM";
    // Generic media focus leaves the requested media type unspecified.
    private static final String ANY_MEDIA_TYPE = "vnd.android.cursor.item/*";
    // Gemini can leave the spoken app name at the end of the query.
    private static final Pattern SPOKEN_MORPHE_SUFFIX = Pattern.compile(
            " (?:on )?(?:(?:yt )?music )?mor(?:ph?|[bf])[ey]?(?: (?:yt )?music)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FEATURED_ARTISTS = Pattern.compile(" \\(feat\\. ([^()]+)\\)$", Pattern.CASE_INSENSITIVE);

    @Nullable
    private static CompletableFuture<String> pendingSearch;

    private AndroidAutoVoicePlaybackPatch() {}

    /**
     * Gemini has already chosen the player. Only handle the Google app's requests during projection.
     * @return false to leave the search to YTM.
     */
    @MainThread
    public static boolean playFromSearch(VoicePlayback playback, @Nullable String query,
                                         @Nullable Bundle extras, @Nullable String callerPackage) {
        if (!GOOGLE_APP_PACKAGE.equals(callerPackage) || !isAndroidAutoConnected()) return false;

        try {
            if (pendingSearch != null) pendingSearch.cancel(false);
            pendingSearch = null;
            VoiceSearch search = VoiceSearch.from(query, extras == null ? Bundle.EMPTY : extras);
            if (search == null || search.query().isEmpty()) return false;

            if (search.matchesPlaylist("liked songs", "liked music")) {
                String mediaId = createPlaylistMediaId(LIKED_MUSIC_PLAYLIST_ID);
                if (mediaId != null) playback.patch_playSearchResult(mediaId, extras);
                return true;
            }

            PhoneSearchClient client = getPhoneSearchClient();
            // YTM can play unrelated media if a Google app search falls back to its native resolver.
            if (client == null) return true;

            Bundle playbackExtras = extras == null ? null : new Bundle(extras);
            var catalog = new CompletableFuture<List<SearchResult>>();
            var result = new CompletableFuture<String>();
            pendingSearch = result;
            var deadline = new AndroidAutoDeadline(true, () -> result.cancel(false));
            deadline.start();
            result.whenComplete((ignored, error) -> catalog.cancel(false));
            result.whenCompleteAsync((mediaId, error) -> {
                deadline.cancel();
                if (pendingSearch != result) return;
                pendingSearch = null;
                if (result.isCancelled()) return;
                if (error != null) Logger.printException(() -> "Could not resolve Android Auto voice search", error);
                if (mediaId == null || client != getPhoneSearchClient() || !isAndroidAutoConnected()) return;
                try {
                    playback.patch_playSearchResult(mediaId, playbackExtras);
                } catch (Exception ex) {
                    Logger.printException(() -> "Could not play Android Auto voice search result", ex);
                }
            }, Utils::runOnMainThread);
            catalog.thenAccept(items -> search.resolve(items, result)).exceptionally(error -> {
                result.completeExceptionally(error);
                return null;
            });
            BACKGROUND_EXECUTOR.execute(() -> AndroidAutoSearchPatch.request(client, search.query(), false, null, catalog));
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "Could not handle Android Auto voice search", ex);
            return false;
        }
    }

    /** Ordered from weakest to strongest so match ranks can be compared directly. */
    enum VoiceMatch { NONE, TITLE, TOP_TITLE, TITLE_AND_DETAIL, TOP_TITLE_AND_DETAIL, MEDIA_TYPE }

    /** Holds the catalog query and the media details that a result must match. */
    record VoiceSearch(String query, @Nullable ResultCategory category, String name, String artist, String album) {
        /**
         * Uses the specific focus or infers the media type from the extras.
         * @return the search to resolve, or null for an unsupported focus.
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
            if (!name.isEmpty()) query = (name + " " + artist + " " + album).trim();
        }

        boolean matchesPlaylist(String... names) {
            if (!artist.isEmpty() || (category != null && category != ResultCategory.PLAYLISTS)) return false;
            for (String alias : names) if (matchesText(alias)) return true;
            return false;
        }

        /**
         * Takes the first playable ID at the strongest rank. Every result at that rank contributes
         * to the media type check, and a tie across types yields no ID.
         */
        void resolve(List<SearchResult> results, CompletableFuture<String> playback) {
            // Gemini can drop "my" or split "Supermix". Only the generated mix belongs to this account.
            final boolean supermix = matchesPlaylist("supermix", "super mix", "my supermix", "my super mix");
            VoiceMatch best = VoiceMatch.NONE;
            ResultCategory matchedCategory = null;
            String mediaId = null;
            for (SearchResult result : results) {
                if (supermix) {
                    if (result.title().equalsIgnoreCase("My Supermix") && result.isMix()) {
                        playback.complete(result.mediaId());
                        return;
                    }
                    continue;
                }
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
            // Gemini can send just the playlist name. Check the user's playlists before taking a
            // secondary catalog result such as an artist with the same name.
            if (!supermix && artist.isEmpty() && (category == ResultCategory.PLAYLISTS
                    || (category == null && best.compareTo(VoiceMatch.TOP_TITLE) < 0))) {
                findLibraryPlaylist(this::matchesPlaylistTitle, playback, mediaId);
            } else {
                playback.complete(mediaId);
            }
        }

        boolean matchesPlaylistTitle(String title) {
            return name.isEmpty() ? matchQuery(title, "playlist", VoiceMatch.TITLE) != VoiceMatch.NONE
                    : name.equalsIgnoreCase(title);
        }

        /** Ranks a candidate only if it matches the requested media type and any supplied details. */
        VoiceMatch match(SearchResult result) {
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
            if (!name.isEmpty() && !name.equalsIgnoreCase(title)) return VoiceMatch.NONE;
            boolean artistMatches = artist.isEmpty()
                    || (result.category() == ResultCategory.ARTISTS && artist.equalsIgnoreCase(title));
            boolean albumMatches = album.isEmpty();
            VoiceMatch titleMatch = result.topResult() ? VoiceMatch.TOP_TITLE : VoiceMatch.TITLE;
            VoiceMatch detailMatch = result.topResult() ? VoiceMatch.TOP_TITLE_AND_DETAIL : VoiceMatch.TITLE_AND_DETAIL;
            VoiceMatch match = name.isEmpty() ? matchQuery(title, kind, titleMatch) : titleMatch;
            for (String entry : subtitle.split(" • ")) {
                String detail = entry.trim();
                artistMatches |= artist.equalsIgnoreCase(detail);
                albumMatches |= album.equalsIgnoreCase(detail);
                if (!name.isEmpty() || detail.isEmpty() || match == VoiceMatch.MEDIA_TYPE) continue;
                VoiceMatch joined = matchQuery(title + " " + detail, kind, detailMatch);
                VoiceMatch by = matchQuery(title + " by " + detail, kind, detailMatch);
                if (joined.compareTo(match) > 0) match = joined;
                if (by.compareTo(match) > 0) match = by;
            }
            return artistMatches && albumMatches ? match : VoiceMatch.NONE;
        }

        /** Ranks a media type prefix or suffix above an otherwise exact match. */
        private VoiceMatch matchQuery(String text, String kind, VoiceMatch exact) {
            if (matchesText(kind + " " + text) || matchesText("the " + kind + " " + text)
                    || matchesText(text + " " + kind)) return VoiceMatch.MEDIA_TYPE;
            return matchesText(text) ? exact : VoiceMatch.NONE;
        }

        /** Allows a spoken Morphe suffix only after the expected text matches exactly, ignoring case. */
        private boolean matchesText(String text) {
            return query.regionMatches(true, 0, text, 0, text.length())
                    && (text.length() == query.length()
                    || SPOKEN_MORPHE_SUFFIX.matcher(query).region(text.length(), query.length()).matches());
        }
    }
}
