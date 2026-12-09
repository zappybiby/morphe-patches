/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3852
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoPatch.BACKGROUND_EXECUTOR;
import static app.morphe.extension.music.patches.AndroidAutoPatch.DEADLINE_MS;
import static app.morphe.extension.music.patches.AndroidAutoPatch.createPlayableSearchResults;
import static app.morphe.extension.music.patches.AndroidAutoPatch.createPlaylistMediaId;
import static app.morphe.extension.music.patches.AndroidAutoPatch.isAndroidAutoConnected;
import static app.morphe.extension.music.patches.AndroidAutoPatch.mainHandler;
import static app.morphe.extension.music.patches.AndroidAutoPatch.playbackMediaId;

import android.os.Bundle;
import android.provider.MediaStore;
import android.support.v4.media.MediaBrowserCompat;

import androidx.annotation.Nullable;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.MessageLite;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.BrowseResponseOuterClass.SearchResponse;

/**
 * Uses YTM's phone catalog for typed search and voice playback in Android Auto.
 * Typed searches keep YTM's local Library path and delay catalog requests by 250 ms.
 */
@SuppressWarnings("unused")
public final class AndroidAutoSearchPatch {
    /** Added to YTM's phone search client to select catalog or uploaded music. */
    public interface PhoneSearchClient {
        ListenableFuture<PhoneSearchResponse> patch_search(String query, boolean uploaded,
                                                          @Nullable String params, Executor executor);
    }

    /** Exposes the search response returned by the phone client. */
    public interface PhoneSearchResponse {
        MessageLite patch_getResponse();
    }

    /** Added to YTM's Auto search request to read the query and return results. */
    public interface SearchRequest {
        @Nullable String patch_query();
        /** YTM reports null as a failed search; an empty list means success with no matches. */
        void patch_deliverSearchResults(@Nullable List<MediaBrowserCompat.MediaItem> playableResults);
    }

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
    private static final long TYPING_DELAY_MS = 250;
    @Nullable
    private static SearchLoad pendingSearch;
    private static final Map<SearchRequest, SearchCompletion> searchCompletions = new WeakHashMap<>();
    @Nullable
    private static volatile PhoneSearchClient phoneSearchClient;

    private AndroidAutoSearchPatch() {}

    /** Injection point. Saves YTM's search client when its Android Auto service starts. */
    public static void setPhoneSearchClient(@Nullable PhoneSearchClient client) {
        phoneSearchClient = client;
    }

    // Voice playback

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
        PhoneSearchClient client = phoneSearchClient;
        // Consume the request while the catalog is unavailable to avoid playing an unrelated result.
        if (client == null) return true;

        Bundle playbackExtras = extras == null ? null : new Bundle(extras);
        var result = new CompletableFuture<String>();
        Runnable timeout = () -> result.complete(null);
        mainHandler.postDelayed(timeout, DEADLINE_MS);
        result.whenCompleteAsync((mediaId, error) -> {
            mainHandler.removeCallbacks(timeout);
            if (error != null) Logger.printException(() -> "Could not resolve Android Auto voice search", error);
            if (mediaId == null || client != phoneSearchClient) return;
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
        if (result.isDone() || client != phoneSearchClient) return;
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
            if (match != best) {
                best = match;
                matchedCategory = null;
                mediaId = null;
                ambiguous = false;
            }
            if (matchedCategory != null && matchedCategory != result.category()) {
                ambiguous = true;
                continue;
            }
            matchedCategory = result.category();
            if (mediaId == null) mediaId = playbackMediaId(result.playCommandBytes(), result.preservePlaybackCommand());
        }
        return ambiguous ? null : mediaId;
    }

    /** Ordered from weakest to strongest so match ranks can be compared directly. */
    private enum VoiceMatch { NONE, TITLE, TOP_TITLE, TITLE_AND_DETAIL, MEDIA_TYPE }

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
            // Prefer a top result for a title match. A matched detail or media type ranks higher.
            VoiceMatch titleMatch = result.topResult() ? VoiceMatch.TOP_TITLE : VoiceMatch.TITLE;
            VoiceMatch match = name.isEmpty() ? matchQuery(result.title(), kind, titleMatch) : titleMatch;
            for (String entry : result.subtitle().split(" • ")) {
                String detail = entry.trim();
                artistMatches |= artist.equalsIgnoreCase(detail);
                albumMatches |= album.equalsIgnoreCase(detail);
                if (!name.isEmpty() || detail.isEmpty() || match == VoiceMatch.MEDIA_TYPE) continue;
                VoiceMatch joined = matchQuery(result.title() + " " + detail, kind, VoiceMatch.TITLE_AND_DETAIL);
                VoiceMatch by = matchQuery(result.title() + " by " + detail, kind, VoiceMatch.TITLE_AND_DETAIL);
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

    /** Injection point. Gives YTM-handled searches a deadline so an offline request cannot keep loading indefinitely. */
    public static void onSearchRequest(SearchRequest request) {
        SearchLoad previous;
        synchronized (AndroidAutoSearchPatch.class) {
            previous = pendingSearch;
            if (previous != null && previous.query.equals(request.patch_query())) previous = null;
        }
        // Clearing the query can return through YTM's local-search path before handleSearch runs.
        if (previous != null) previous.finish(Collections.emptyList());
        synchronized (searchCompletions) {
            SearchCompletion completion = searchCompletions.computeIfAbsent(request, ignored -> new SearchCompletion());
            if (completion.delivered || completion.timeout != null) return;
            // A completed request may still receive a late native callback. Keep its completion state until YTM
            // releases it, without letting this timer or the map keep the request alive.
            WeakReference<SearchRequest> reference = new WeakReference<>(request);
            completion.timeout = () -> {
                SearchRequest pending = reference.get();
                if (pending == null) return;
                try { pending.patch_deliverSearchResults(null); }
                catch (Exception ex) { Logger.printException(() -> "Could not finish Android Auto search", ex); }
            };
            mainHandler.postDelayed(completion.timeout, DEADLINE_MS);
        }
    }

    /** Injection point before YTM delivers results. Allows each request to complete only once, including on timeout. */
    public static boolean onSearchResult(SearchRequest request) {
        synchronized (searchCompletions) {
            SearchCompletion completion = searchCompletions.computeIfAbsent(request, ignored -> new SearchCompletion());
            if (completion.delivered) return false;
            completion.delivered = true;
            completion.cancelDeadline();
            return true;
        }
    }

    private static final class SearchCompletion {
        boolean delivered;
        @Nullable
        Runnable timeout;

        void cancelDeadline() {
            if (timeout != null) mainHandler.removeCallbacks(timeout);
            timeout = null;
        }
    }

    // Search submission and typing delay

    /**
     * Injection point after YTM's caller and local-search checks. Queues a phone search after typing stops.
     * @return true when the patch will deliver results; false to continue YTM's native search.
     */
    public static boolean handleSearch(SearchRequest request) {
        PhoneSearchClient client = phoneSearchClient;
        if (client == null) return false;
        String query = request.patch_query();
        if (query == null || query.trim().isEmpty()) return false;
        synchronized (searchCompletions) {
            SearchCompletion completion = searchCompletions.get(request);
            if (completion != null) completion.cancelDeadline();
        }
        SearchLoad load;
        SearchLoad previous;
        synchronized (AndroidAutoSearchPatch.class) {
            previous = pendingSearch;
            if (previous != null && !previous.finished.get()
                    && previous.client == client && previous.query.equals(query)) {
                // Repeated queries keep the original deadline so they cannot prolong loading indefinitely.
                previous.requests.add(request);
                return true;
            }
            pendingSearch = load = new SearchLoad(request, client, query);
        }
        if (previous != null) previous.finish(Collections.emptyList());
        mainHandler.postDelayed(load.timeout, DEADLINE_MS);
        mainHandler.postDelayed(load.submit, TYPING_DELAY_MS);
        return true;
    }

    /** Identical queries share a pending load and its deadline; each caller completes once. */
    private static final class SearchLoad {
        final PhoneSearchClient client;
        final String query;
        final AtomicBoolean finished = new AtomicBoolean();
        final CompletableFuture<List<SearchResult>> catalog = new CompletableFuture<>();
        final CompletableFuture<List<SearchResult>> uploads = new CompletableFuture<>();
        final List<ListenableFuture<PhoneSearchResponse>> pendingResponses = new ArrayList<>();
        final Runnable timeout = this::finishAvailableResults;
        final List<SearchRequest> requests = new ArrayList<>();
        final Runnable submit;

        SearchLoad(SearchRequest request, PhoneSearchClient client, String query) {
            this.client = client;
            this.query = query;
            requests.add(request);
            submit = () -> BACKGROUND_EXECUTOR.execute(this::start);
        }

        void start() {
            if (finished.get()) return;
            if (client != phoneSearchClient) {
                finish(Collections.emptyList());
                return;
            }
            CompletableFuture.allOf(catalog, uploads).whenComplete((ignored, error) -> finishAvailableResults());
            request(false, null, catalog);
            request(true, null, uploads);
        }

        void finishAvailableResults() {
            if (finished.get()) return;
            try {
                finish(availableResults());
            } catch (Exception ex) {
                Logger.printException(() -> "Could not finish Android Auto search", ex);
                finish(null);
            }
        }

        void finish(@Nullable List<MediaBrowserCompat.MediaItem> playableResults) {
            if (!finished.compareAndSet(false, true)) return;
            mainHandler.removeCallbacks(timeout);
            mainHandler.removeCallbacks(submit);
            synchronized (AndroidAutoSearchPatch.class) {
                if (pendingSearch == this) pendingSearch = null;
            }
            synchronized (pendingResponses) {
                for (var response : pendingResponses) response.cancel(true);
            }
            Utils.runOnMainThread(() -> deliver(playableResults));
        }

        void deliver(@Nullable List<MediaBrowserCompat.MediaItem> playableResults) {
            for (SearchRequest request : requests) {
                try {
                    request.patch_deliverSearchResults(playableResults);
                } catch (Exception ex) {
                    Logger.printException(() -> "Could not deliver Android Auto search results", ex);
                }
            }
        }

        private void request(boolean uploaded, @Nullable String params, CompletableFuture<List<SearchResult>> results) {
            if (finished.get()) return;
            try {
                var response = client.patch_search(query, uploaded, params, BACKGROUND_EXECUTOR);
                synchronized (pendingResponses) {
                    if (finished.get()) {
                        response.cancel(true);
                        return;
                    }
                    pendingResponses.add(response);
                }

                response.addListener(() -> {
                    if (finished.get()) return;
                    try {
                        var contents = SearchResponse.parseFrom(response.get().patch_getResponse().toByteArray()).getContents();
                        String uploadParams = uploaded && params == null
                                ? AndroidAutoSearchResponseParser.uploadedSearchParams(contents) : "";
                        // The first response supplies the Uploads tab; follow its parameters to load the results.
                        if (!uploadParams.isEmpty()) {
                            request(true, uploadParams, results);
                        } else {
                            results.complete(AndroidAutoSearchResponseParser.parseSearchResults(contents, uploaded));
                        }
                    } catch (Exception ex) {
                        results.completeExceptionally(ex);
                    }
                }, BACKGROUND_EXECUTOR);
            } catch (Exception ex) {
                results.completeExceptionally(ex);
            }
        }

        /** Keeps catalog or upload results when the other request fails or exceeds the Auto deadline. */
        @Nullable
        List<MediaBrowserCompat.MediaItem> availableResults() {
            List<SearchResult> combined = new ArrayList<>();
            boolean completed = false;
            for (var response : List.of(catalog, uploads)) {
                if (!response.isDone() || response.isCancelled()) continue;
                try {
                    var results = response.getNow(null);
                    if (results == null) continue;
                    completed = true;
                    combined.addAll(results);
                } catch (Exception ex) {
                    Logger.printException(() -> "Could not read Android Auto search response", ex);
                }
            }
            return completed ? createPlayableSearchResults(combined) : null;
        }
    }

}
