/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3852
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoPatch.BACKGROUND_EXECUTOR;
import static app.morphe.extension.music.patches.AndroidAutoPatch.DEADLINE_MS;
import static app.morphe.extension.music.patches.AndroidAutoPatch.createPlaylistMediaId;
import static app.morphe.extension.music.patches.AndroidAutoPatch.isAndroidAutoConnected;
import static app.morphe.extension.music.patches.AndroidAutoPatch.mainHandler;
import static app.morphe.extension.music.patches.AndroidAutoPatch.playbackMediaId;
import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.getPhoneSearchClient;

import android.os.Bundle;
import android.provider.MediaStore;

import androidx.annotation.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.AndroidAutoSearchPatch.PhoneSearchClient;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.BrowseResponseOuterClass.SearchResponse;

/** Resolves Android Auto voice requests through YTM's phone catalog and native player. */
@SuppressWarnings("unused")
public final class AndroidAutoVoicePlaybackPatch {
    /** Bridge to YTM's resolved media session caller. */
    public interface PlaybackCaller {
        /** Returns the resolved package name, if available. */
        @Nullable
        String patch_packageName();
    }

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

    private AndroidAutoVoicePlaybackPatch() {}

    /**
     * Handles the Google app's search during Android Auto projection, after the app has chosen this player.
     * The lookup runs off the main thread.
     *
     * @return true to consume the request, or false to continue YTM's search.
     */
    public static boolean playFromSearch(VoicePlayback playback, @Nullable String query,
                                         @Nullable Bundle extras, PlaybackCaller caller) {
        if (!GOOGLE_APP_PACKAGE.equals(caller.patch_packageName())
                || !isAndroidAutoConnected()) return false;

        VoiceSearch search = VoiceSearch.from(query, extras == null ? Bundle.EMPTY : extras);
        if (search == null || search.query().isEmpty()) return false;
        PhoneSearchClient client = getPhoneSearchClient();
        // Consume the request while the catalog is unavailable to avoid playing an unrelated result.
        if (client == null) return true;

        Bundle playbackExtras = extras == null ? null : new Bundle(extras);
        var result = new CompletableFuture<String>();
        Runnable timeout = () -> result.complete(null);
        mainHandler.postDelayed(timeout, DEADLINE_MS);
        result.whenCompleteAsync((mediaId, error) -> {
            mainHandler.removeCallbacks(timeout);
            if (error != null) Logger.printException(() -> "Could not resolve Android Auto voice search", error);
            if (mediaId == null || client != getPhoneSearchClient()) return;
            try {
                playback.patch_playSearchResult(mediaId, playbackExtras);
            } catch (Exception ex) {
                Logger.printException(() -> "Could not play Android Auto voice search result", ex);
            }
        }, Utils::runOnMainThread);
        BACKGROUND_EXECUTOR.execute(() -> searchCatalog(client, search, result));
        return true;
    }

    /**
     * Resolves the voice query to a native media ID. Completing the shared result cancels
     * the catalog request, including when the deadline expires.
     */
    private static void searchCatalog(PhoneSearchClient client, VoiceSearch search,
                                      CompletableFuture<String> result) {
        if (result.isDone() || client != getPhoneSearchClient()) return;
        try {
            // Gemini can send either name for the same library playlist.
            if ((search.category() == null || search.category() == ResultCategory.PLAYLISTS)
                    && (search.matchesText("liked songs") || search.matchesText("liked music"))) {
                result.complete(createPlaylistMediaId(LIKED_MUSIC_PLAYLIST_ID));
                return;
            }
            var request = client.patch_search(search.query(), false, null, BACKGROUND_EXECUTOR);
            result.whenComplete((ignored, error) -> request.cancel(true));
            request.addListener(() -> {
                if (result.isDone()) return;
                try {
                    var contents = SearchResponse.parseFrom(request.get().patch_getResponse().toByteArray()).getContents();
                    result.complete(findMediaId(AndroidAutoSearchResponseParser.parseSearchResults(contents, false), search));
                } catch (Exception ex) {
                    result.completeExceptionally(ex);
                }
            }, BACKGROUND_EXECUTOR);
        } catch (Exception ex) {
            result.completeExceptionally(ex);
        }
    }

    /**
     * Takes the first playable ID at the strongest rank. Every result at that rank contributes
     * to the media type check, and a tie across types yields no ID.
     */
    @Nullable
    private static String findMediaId(List<SearchResult> results, VoiceSearch search) {
        VoiceMatch best = VoiceMatch.NONE;
        ResultCategory matchedCategory = null;
        String mediaId = null;
        boolean ambiguous = false;
        for (SearchResult result : results) {
            VoiceMatch match = search.match(result);
            if (match == VoiceMatch.NONE || match.compareTo(best) < 0) continue;
            String candidate = playbackMediaId(result.playCommandBytes(), result.preservePlaybackCommand());
            if (candidate == null) continue;
            if (match != best) {
                best = match;
                matchedCategory = result.category();
                mediaId = candidate;
                ambiguous = false;
            } else if (matchedCategory != result.category()) {
                ambiguous = true;
            }
        }
        return ambiguous ? null : mediaId;
    }

    /** Ordered from weakest to strongest so match ranks can be compared directly. */
    private enum VoiceMatch { NONE, TITLE, TOP_TITLE, TITLE_AND_DETAIL, TOP_TITLE_AND_DETAIL, MEDIA_TYPE }

    /** Holds the catalog query and the media details that a result must match. */
    private record VoiceSearch(String query, @Nullable ResultCategory category, String name,
                               String artist, String album) {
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
            ResultCategory category = switch (focus) {
                case MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> ResultCategory.SONGS;
                case MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> ResultCategory.ALBUMS;
                case MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> ResultCategory.ARTISTS;
                case MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE -> ResultCategory.PLAYLISTS;
                default -> null;
            };
            if (category == null) {
                if (!focus.isEmpty() && !ANY_MEDIA_TYPE.equals(focus)) return null;
                if (!title.isEmpty()) category = ResultCategory.SONGS;
                else if (!playlist.isEmpty()) category = ResultCategory.PLAYLISTS;
                else if (!album.isEmpty()) category = ResultCategory.ALBUMS;
                // An artist can qualify a song query, so infer an artist request only when the query is empty.
                else if (!artist.isEmpty() && rawQuery.isEmpty()) category = ResultCategory.ARTISTS;
            }
            String name = category == null ? "" : switch (category) {
                case SONGS -> title;
                case ALBUMS -> album;
                case ARTISTS -> artist;
                case PLAYLISTS -> playlist;
                default -> "";
            };
            String requestedArtist = category == null || category == ResultCategory.SONGS
                    || category == ResultCategory.ALBUMS ? artist : "";
            String requestedAlbum = category == ResultCategory.SONGS ? album : "";
            String searchQuery = name.isEmpty() ? rawQuery
                    : (name + " " + requestedArtist + " " + requestedAlbum).trim();
            return new VoiceSearch(searchQuery, category, name, requestedArtist, requestedAlbum);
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
            if (kind.isEmpty() || (!name.isEmpty() && !name.equalsIgnoreCase(result.title()))) return VoiceMatch.NONE;
            boolean artistMatches = artist.isEmpty()
                    || (result.category() == ResultCategory.ARTISTS && artist.equalsIgnoreCase(result.title()));
            boolean albumMatches = album.isEmpty();
            // Prefer the catalog's top result when the same media details match.
            VoiceMatch titleMatch = result.topResult() ? VoiceMatch.TOP_TITLE : VoiceMatch.TITLE;
            VoiceMatch detailMatch = result.topResult() ? VoiceMatch.TOP_TITLE_AND_DETAIL : VoiceMatch.TITLE_AND_DETAIL;
            VoiceMatch match = name.isEmpty() ? matchQuery(result.title(), kind, titleMatch) : titleMatch;
            for (String entry : result.subtitle().split(" • ")) {
                String detail = entry.trim();
                artistMatches |= artist.equalsIgnoreCase(detail);
                albumMatches |= album.equalsIgnoreCase(detail);
                if (!name.isEmpty() || detail.isEmpty() || match == VoiceMatch.MEDIA_TYPE) continue;
                VoiceMatch joined = matchQuery(result.title() + " " + detail, kind, detailMatch);
                VoiceMatch by = matchQuery(result.title() + " by " + detail, kind, detailMatch);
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
