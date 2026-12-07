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
import static app.morphe.extension.music.patches.AndroidAutoPatch.mainHandler;
import static app.morphe.extension.music.patches.AndroidAutoPatch.playbackMediaId;

import android.os.Bundle;
import android.provider.MediaStore;
import android.support.v4.media.MediaBrowserCompat;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.InvalidProtocolBufferException;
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
import java.util.concurrent.atomic.AtomicReference;

import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.BrowseResponseOuterClass.SearchResponse;

/**
 * Supplies playable phone search results while retaining YTM's local Library search and caller checks.
 * Delays query submission by 250 ms so further typing can replace it.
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

    public interface PlaybackCaller {
        @Nullable
        String patch_packageName();
    }

    public interface VoicePlayback {
        void patch_playOriginalSearch(@Nullable String query, @Nullable Bundle extras, PlaybackCaller caller);
        void patch_playSearchResult(String mediaId, @Nullable Bundle extras, PlaybackCaller caller);
    }

    private static final String ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead";
    private static final String ANY_MEDIA_TYPE = "vnd.android.cursor.item/*";
    private static final long TYPING_DELAY_MS = 250;
    @Nullable
    private static SearchLoad pendingSearch;
    private static final Map<SearchRequest, SearchCompletion> searchCompletions = new WeakHashMap<>();
    @Nullable
    private static volatile PhoneSearchClient phoneSearchClient;
    private static final AtomicReference<VoiceSearch> pendingVoiceSearch = new AtomicReference<>();

    private AndroidAutoSearchPatch() {}

    /** Injection point. Saves YTM's search client when its Android Auto service starts. */
    public static void setPhoneSearchClient(@Nullable PhoneSearchClient client) {
        if (phoneSearchClient == client) return;
        phoneSearchClient = client;
        cancelVoiceSearch();
    }

    // Voice playback

    /** Tries the phone catalog for Android Auto song requests before using YTM's voice search. */
    public static boolean playFromSearch(VoicePlayback playback, @Nullable String query,
                                         @Nullable Bundle extras, PlaybackCaller caller) {
        cancelVoiceSearch();
        PhoneSearchClient client = phoneSearchClient;
        if (client == null || !ANDROID_AUTO_PACKAGE.equals(caller.patch_packageName())) return false;

        Bundle searchExtras = extras == null ? Bundle.EMPTY : extras;
        String focus = searchExtras.getString(MediaStore.EXTRA_MEDIA_FOCUS);
        if (!TextUtils.isEmpty(focus) && !MediaStore.Audio.Media.ENTRY_CONTENT_TYPE.equals(focus)
                && !ANY_MEDIA_TYPE.equals(focus)) return false;

        String title = searchExtras.getString(MediaStore.EXTRA_MEDIA_TITLE);
        String catalogQuery = query;
        if (!TextUtils.isEmpty(title)) {
            String artist = searchExtras.getString(MediaStore.EXTRA_MEDIA_ARTIST);
            catalogQuery = TextUtils.isEmpty(artist) ? title : title + " " + artist;
        }
        if (catalogQuery == null || catalogQuery.trim().isEmpty()) return false;

        VoiceSearch search = new VoiceSearch(client, playback, caller, query,
                extras == null ? null : new Bundle(extras), catalogQuery.trim(), title);
        replaceVoiceSearch(search);
        mainHandler.postDelayed(search.timeout, DEADLINE_MS);
        BACKGROUND_EXECUTOR.execute(search::start);
        return true;
    }

    /** A new request or a tap on a media item supersedes a pending voice search. */
    public static void cancelVoiceSearch() {
        replaceVoiceSearch(null);
    }

    private static void replaceVoiceSearch(@Nullable VoiceSearch search) {
        VoiceSearch previous = pendingVoiceSearch.getAndSet(search);
        if (previous != null) previous.cancel();
    }

    private static final class VoiceSearch {
        final PhoneSearchClient client;
        final VoicePlayback playback;
        final PlaybackCaller caller;
        @Nullable final String query;
        @Nullable final Bundle extras;
        final String catalogQuery;
        final String title;
        final Runnable timeout = () -> finish(null);
        @Nullable volatile ListenableFuture<PhoneSearchResponse> response;

        VoiceSearch(PhoneSearchClient client, VoicePlayback playback, PlaybackCaller caller,
                    @Nullable String query, @Nullable Bundle extras, String catalogQuery, @Nullable String title) {
            this.client = client;
            this.playback = playback;
            this.caller = caller;
            this.query = query;
            this.extras = extras;
            this.catalogQuery = catalogQuery;
            this.title = TextUtils.isEmpty(title) ? catalogQuery : title;
        }

        void start() {
            if (pendingVoiceSearch.get() != this || client != phoneSearchClient) return;
            try {
                var request = client.patch_search(catalogQuery, false, null, BACKGROUND_EXECUTOR);
                response = request;
                if (pendingVoiceSearch.get() != this) {
                    request.cancel(true);
                    return;
                }
                request.addListener(() -> {
                    if (pendingVoiceSearch.get() != this) return;
                    try {
                        String mediaId = findSongMediaId(request.get());
                        Utils.runOnMainThread(() -> finish(mediaId));
                    } catch (Exception ex) {
                        Logger.printException(() -> "Could not resolve Android Auto voice search", ex);
                        Utils.runOnMainThread(() -> finish(null));
                    }
                }, BACKGROUND_EXECUTOR);
            } catch (Exception ex) {
                Logger.printException(() -> "Could not start Android Auto voice search", ex);
                Utils.runOnMainThread(() -> finish(null));
            }
        }

        @Nullable
        String findSongMediaId(PhoneSearchResponse response) throws InvalidProtocolBufferException {
            var contents = SearchResponse.parseFrom(response.patch_getResponse().toByteArray()).getContents();
            for (SearchResult result : AndroidAutoSearchResponseParser.parseSearchResults(contents, false)) {
                if (result.category() != ResultCategory.SONGS
                        || (!result.topResult() && !result.title().equalsIgnoreCase(title))) continue;
                String mediaId = playbackMediaId(result.playCommandBytes(), result.preservePlaybackCommand());
                if (mediaId != null) return mediaId;
            }
            return null;
        }

        void cancel() {
            mainHandler.removeCallbacks(timeout);
            var request = response;
            if (request != null) request.cancel(true);
        }

        void finish(@Nullable String mediaId) {
            if (!pendingVoiceSearch.compareAndSet(this, null)) return;
            cancel();
            if (client != phoneSearchClient) return;
            try {
                if (mediaId == null) {
                    playback.patch_playOriginalSearch(query, extras, caller);
                } else {
                    playback.patch_playSearchResult(mediaId, extras, caller);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "Could not play Android Auto voice search result", ex);
            }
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
