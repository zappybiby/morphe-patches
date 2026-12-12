/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3341
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.MusicBrowseResponseParser.PLAYLIST_ID;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.WATCH_PLAYLIST;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.isPlayable;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.MessageLite;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Predicate;

import app.morphe.extension.music.patches.MusicSearchResponseParser.SearchResult;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.BrowseResponseOuterClass.SearchResponse;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.MusicPlaylistConfig;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.NavigationEndpoint;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.PlaylistCollectionOptions;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.PlaylistPlaybackOptions;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.PlaylistSupportedConfig;
import app.morphe.extension.shared.innertube.queue.PlaylistQueueRenderer.WatchPlaylistEndpoint;

/** YTM's catalog, Library and playback commands for media sessions and browser requests. */
@SuppressWarnings("unused")
public final class MusicBrowser {
    public interface PhoneBrowseClient {
        ListenableFuture<PhoneBrowseResponse> patch_requestBrowse(
                String browseId, Executor executor);
        ListenableFuture<PhoneBrowseResponse> patch_requestBrowseContinuation(
                String continuation, Executor executor);
        ListenableFuture<PhoneBrowseResponse> patch_requestLibraryPagination(
                Object paginationCommand, Executor executor);
    }

    /**
     * Library's first page contains phone TabRenderer wrappers and their section lists;
     * later pages use {@link #patch_getPaginatedLibraryGrid}.
     */
    public interface PhoneBrowseResponse {
        MessageLite patch_getResponse();
        Iterable<PhoneBrowseTab> patch_getTabs();
        @Nullable GridRenderer patch_getPaginatedLibraryGrid();
    }

    public interface PhoneBrowseTab {
        @Nullable Iterable<?> patch_getSectionContents();
    }

    /** Bridge to YTM's phone Library grid, exposing its items and pagination commands. */
    public interface GridRenderer {
        /**
         * Includes artists and podcasts as well as playlists; filter before returning playlists to Android Auto.
         */
        Iterable<?> patch_getItems();
        /**
         * YTM's pagination commands: NEXT requests the next Library page; RELOAD refreshes the list.
         */
        Iterable<?> patch_getPaginationCommands();
    }

    public interface PhoneBrowseItem {
        /**
         * Returns a playlist page ID, or null for missing or conflicting IDs.
         * YTM throws for non-page commands; {@link #collectPlaylistsFromGrid} skips those items.
         */
        @Nullable String patch_getPlaylistBrowseId();
        @Nullable Uri patch_getArtworkUri();
        @Nullable CharSequence patch_getTitle();
        @Nullable CharSequence patch_getSubtitle();
    }

    /** Browsing collects the whole folder. A voice request stops at its first matching playlist. */
    interface PlaylistLoad {
        boolean isDone();
        void addPlaylist(String playlistId, String title, PhoneBrowseItem item);
        void finish(String reason);
    }

    /** Added to YTM's phone search client to select catalog or uploaded music. */
    public interface PhoneSearchClient {
        ListenableFuture<PhoneSearchResponse> patch_search(String query, boolean uploaded,
                                                          @Nullable String params, Executor executor);
    }

    /** Exposes the search response returned by the phone client. */
    public interface PhoneSearchResponse {
        MessageLite patch_getResponse();
    }

    static final String PHONE_LIBRARY_BROWSE_ID = "FEmusic_library_landing";
    private static final String EPISODES_FOR_LATER_BROWSE_ID = "VLSE";
    static final int MAX_COMMAND_BYTES = 16 * 1024;
    static final Executor BACKGROUND_EXECUTOR = Utils::runOnBackgroundThread;
    static final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Nullable
    private static volatile PhoneBrowseClient phoneBrowseClient;
    @Nullable
    private static volatile PhoneSearchClient phoneSearchClient;

    private MusicBrowser() {}

    /** Injection point. MusicBrowserService provides both clients on startup. */
    public static void setPhoneBrowseClient(PhoneBrowseClient client) {
        phoneBrowseClient = client;
    }

    @Nullable
    static PhoneBrowseClient getPhoneBrowseClient() {
        return phoneBrowseClient;
    }

    /** Injection point. Saves YTM's search client when MusicBrowserService starts. */
    public static void setPhoneSearchClient(@Nullable PhoneSearchClient client) {
        phoneSearchClient = client;
    }

    @Nullable
    static PhoneSearchClient getPhoneSearchClient() {
        return phoneSearchClient;
    }

    /** A typed search completes with the list. Gemini can keep the request open for a Library lookup. */
    static void search(PhoneSearchClient client, String query, boolean uploaded,
                       CompletableFuture<List<SearchResult>> results) {
        search(client, query, uploaded, null, results, results::complete);
    }

    static void search(PhoneSearchClient client, String query, boolean uploaded, @Nullable String params,
                       CompletableFuture<?> request, Consumer<List<SearchResult>> onResults) {
        if (request.isDone()) return;
        try {
            var response = client.patch_search(query, uploaded, params, BACKGROUND_EXECUTOR);
            request.whenComplete((ignored, error) -> response.cancel(true));
            response.addListener(() -> {
                if (request.isDone()) return;
                try {
                    var contents = SearchResponse.parseFrom(response.get().patch_getResponse().toByteArray()).getContents();
                    String uploadParams = uploaded && params == null
                            ? MusicSearchResponseParser.uploadedSearchParams(contents) : "";
                    // The first response supplies the Uploads tab; follow its parameters to load the results.
                    if (!uploadParams.isEmpty()) {
                        search(client, query, true, uploadParams, request, onResults);
                    } else {
                        onResults.accept(MusicSearchResponseParser.parseSearchResults(contents, uploaded));
                    }
                } catch (Exception ex) {
                    request.completeExceptionally(ex);
                }
            }, BACKGROUND_EXECUTOR);
        } catch (Exception ex) {
            request.completeExceptionally(ex);
        }
    }

    // Library > Playlists: native grid loading and pagination

    /** Catalog search omits private playlists and Library search can omit saved public playlists. */
    static void findLibraryPlaylist(Predicate<String> matches, CompletableFuture<String> result,
                                    @Nullable String fallback) {
        PhoneBrowseClient client = phoneBrowseClient;
        if (client == null) {
            result.complete(fallback);
            return;
        }
        requestLibraryPage(client, new PlaylistLoad() {
            @Override
            public boolean isDone() {
                return result.isDone();
            }

            @Override
            public void addPlaylist(String playlistId, String title, PhoneBrowseItem item) {
                if (matches.test(title)) result.complete(createPlaylistMediaId(playlistId));
            }

            @Override
            public void finish(String reason) {
                result.complete(fallback);
            }
        }, null);
    }

    /**
     * Reads Library responses on background threads and follows pagination until no command remains.
     * The first page and later pages have different response formats and need separate parsers.
     */
    static void requestLibraryPage(PhoneBrowseClient client,
                                   PlaylistLoad load,
                                   @Nullable Object paginationCommand) {
        final boolean firstPage = paginationCommand == null;
        ListenableFuture<PhoneBrowseResponse> libraryResponseFuture = firstPage
                ? client.patch_requestBrowse(PHONE_LIBRARY_BROWSE_ID, BACKGROUND_EXECUTOR)
                : client.patch_requestLibraryPagination(paginationCommand, BACKGROUND_EXECUTOR);
        libraryResponseFuture.addListener(() -> {
            if (load.isDone()) return;

            try {
                PhoneBrowseResponse libraryResponse = libraryResponseFuture.get();
                Object nextPaginationCommand = firstPage
                        ? appendInitialLibraryPlaylists(libraryResponse, load)
                        : appendPaginatedLibraryPlaylists(libraryResponse, load);

                if (load.isDone()) return;

                if (nextPaginationCommand != null) {
                    requestLibraryPage(client, load, nextPaginationCommand);
                    return;
                }
                load.finish("completed");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                Logger.printException(() -> "YTM Library request interrupted", ex);
                load.finish("interrupted");
            } catch (ExecutionException | RuntimeException ex) {
                Logger.printException(() -> "YTM Library request failed", ex);
                load.finish("failed");
            }
        }, BACKGROUND_EXECUTOR);
    }

    @Nullable
    private static Object appendInitialLibraryPlaylists(PhoneBrowseResponse libraryResponse,
                                                        PlaylistLoad load) {
        Object paginationCommand = null;
        for (PhoneBrowseTab tab : libraryResponse.patch_getTabs()) {
            Iterable<?> sectionRenderers = tab.patch_getSectionContents();
            if (sectionRenderers == null) continue;
            for (Object sectionRenderer : sectionRenderers) {
                if (!(sectionRenderer instanceof GridRenderer gridRenderer)) continue;
                collectPlaylistsFromGrid(gridRenderer, load);
                if (paginationCommand == null) {
                    paginationCommand = firstPaginationCommand(gridRenderer);
                }
            }
        }

        return paginationCommand;
    }

    @Nullable
    private static Object appendPaginatedLibraryPlaylists(PhoneBrowseResponse libraryResponse,
                                                          PlaylistLoad load) {
        GridRenderer gridRenderer = libraryResponse.patch_getPaginatedLibraryGrid();
        // An unrecognized pagination result ends loading; keep the playlists collected so far.
        if (gridRenderer == null) return null;
        collectPlaylistsFromGrid(gridRenderer, load);
        return firstPaginationCommand(gridRenderer);
    }

    /** Skips unreadable Library items so one failure does not discard the remaining playlists. */
    private static void collectPlaylistsFromGrid(GridRenderer gridRenderer,
                                                 PlaylistLoad load) {
        for (Object libraryItem : gridRenderer.patch_getItems()) {
            if (load.isDone()) return;
            if (!(libraryItem instanceof PhoneBrowseItem)) continue;
            try {
                addLibraryPlaylist((PhoneBrowseItem) libraryItem, load);
            } catch (RuntimeException ex) {
                Logger.printException(() -> "Could not read a phone Library item", ex);
            }
        }
    }

    @Nullable
    private static Object firstPaginationCommand(GridRenderer gridRenderer) {
        // TODO: Check whether pagination needs every command when YTM returns more than one.
        Iterator<?> commands = gridRenderer.patch_getPaginationCommands().iterator();
        return commands.hasNext() ? commands.next() : null;
    }

    // Playlist titles and artwork

    /** Injection point. Exclude artists and shows; skip commands that identify different playlists. */
    @Nullable
    public static String resolvePlaylistBrowseId(@Nullable String firstBrowseId,
                                                 @Nullable String secondBrowseId) {
        if (firstBrowseId != null && !firstBrowseId.startsWith("VL")) firstBrowseId = null;
        if (secondBrowseId != null && !secondBrowseId.startsWith("VL")) secondBrowseId = null;
        if (firstBrowseId == null) return secondBrowseId;
        if (secondBrowseId == null || firstBrowseId.equals(secondBrowseId)) return firstBrowseId;
        return null;
    }

    private static void addLibraryPlaylist(PhoneBrowseItem libraryItem, PlaylistLoad load) {
        String playlistBrowseId = libraryItem.patch_getPlaylistBrowseId();
        if (playlistBrowseId == null) return;
        // TODO: Verify playlist-ID playback for Episodes for Later (VLSE).
        if (EPISODES_FOR_LATER_BROWSE_ID.equals(playlistBrowseId)) return;

        CharSequence titleText = libraryItem.patch_getTitle();
        String title = titleText == null ? "" : titleText.toString();
        if (title.isEmpty()) return;
        // Phone page IDs prefix playback playlist IDs with "VL".
        load.addPlaylist(playlistBrowseId.substring(2), title, libraryItem);
    }

    /** Replaced during patching with calls to YTM's playlist command builder and media ID encoder. */
    @Nullable
    @SuppressWarnings("SameReturnValue")
    static String createPlaylistMediaId(String playlistId) {
        return null;
    }

    private static final int ORDERED_PLAYBACK = 2;
    private static final int UPLOADED_COLLECTION = 1;
    private static final int CATALOG_COLLECTION = 2;

    /** Ordered playlist commands for podcasts and uploaded music. */
    static byte[] orderedPlaylistCommand(String playlistId, boolean uploaded) {
        if (playlistId.isEmpty()) return new byte[0];
        var collection = PlaylistCollectionOptions.newBuilder()
                .setCollectionType(uploaded ? UPLOADED_COLLECTION : CATALOG_COLLECTION);
        var playlist = WatchPlaylistEndpoint.newBuilder()
                .setPlaylistId(playlistId)
                .setPlaybackOptions(PlaylistPlaybackOptions.newBuilder().setPlaybackOrder(ORDERED_PLAYBACK))
                .setSupportedConfig(PlaylistSupportedConfig.newBuilder()
                        .setMusicConfig(MusicPlaylistConfig.newBuilder().setCollectionOptions(collection)));
        return NavigationEndpoint.newBuilder().setWatchPlaylistEndpoint(playlist).build().toByteArray();
    }

    static final String RADIO_PLAYLIST_PREFIX = "RD";

    /** @return the media ID that plays this command, or null if the command cannot be played. */
    @Nullable
    static String playbackMediaId(byte[] playCommandBytes, boolean preserveCommand) {
        if (playCommandBytes.length > MAX_COMMAND_BYTES) return null;
        var playCommand = new ProtoMessage(playCommandBytes);
        if (!isPlayable(playCommand)) return null;
        String playlistId = playCommand.messageField(WATCH_PLAYLIST).stringField(PLAYLIST_ID);
        // A menu's playlist action may shuffle; use ordered playback for albums and playlists.
        // Preserve YTM's "Start radio" action, which plays a generated mix.
        if (!preserveCommand && !playlistId.isEmpty() && !playlistId.startsWith(RADIO_PLAYLIST_PREFIX)) {
            return createPlaylistMediaId(playlistId);
        }
        return encodeCommand(playCommandBytes);
    }

    /** Replaced during patching with YTM's command parser and media ID encoder. */
    private static String encodeCommand(byte[] command) {
        throw new UnsupportedOperationException("Music command bridge was not installed");
    }
}
