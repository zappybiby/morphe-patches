/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3852
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.MusicBrowseResponseParser.BROWSE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.BROWSE_ID;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.COMPONENT_MODEL;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.COMPONENT_TYPE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.ELEMENT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.ELEMENT_TYPE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.IMAGE_CONTENT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.INNERTUBE_COMMAND;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.ITEM_SECTION;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.ITEM_SECTION_CONTENTS;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.MENU;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.MENU_CONTENT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.MENU_ENDPOINT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.MUSIC_SHELF;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.MUSIC_SHELF_CONTENTS;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.NEW_ELEMENT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.PLAYLIST_ID;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_IMAGE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_MENU;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_ROWS;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_ROWS_ITEMS;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_SUBTITLE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_TAP;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.RESULT_TITLE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SECTION_LIST_CONTENTS;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SHELF_ITEM;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SHELF_ITEM_IMAGE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SHELF_ITEM_MENU;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SHELF_ITEM_SUBTITLE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SHELF_ITEM_TAP;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.SHELF_ITEM_TITLE;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TEXT_CONTENT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.THUMBNAIL;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.THUMBNAIL_CONTENTS;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TOP_RESULT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TOP_RESULT_CONTENT;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TOP_RESULT_MENU;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TOP_RESULT_PRIMARY;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TOP_RESULT_RELATED;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.TOP_RESULT_TAP;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.WATCH;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.WATCH_PLAYLIST;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.artwork;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.episodeSubtitle;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.isPlayable;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.menuSubtitle;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.playCommand;
import static app.morphe.extension.music.patches.MusicBrowseResponseParser.textRuns;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import app.morphe.extension.shared.innertube.BrowseResponseOuterClass.PageContents;
import app.morphe.extension.shared.innertube.BrowseResponseOuterClass.TabRenderer;

/** Reads titles, artwork, and playback actions from phone search responses. */
@SuppressWarnings("unused")
final class MusicSearchResponseParser {
    private static final String CATALOG_TAB_ID = "music_search_catalog";
    private static final String UPLOADS_TAB_ID = "music_search_upload";

    private static final int COMPACT_RESULT_CARD = 1_297;
    private static final int COMPACT_RESULT_CONTENT = 1;
    private static final int COMPACT_RESULT_HEADER = 1;
    private static final int COMPACT_RESULT_ROWS = 2;

    private static final int TOP_RESULT_COMPONENTS = 9;
    private static final int TOP_RESULT_CARD = 1;
    private static final int TOP_RESULT_RELATED_ROW = 2;

    private static final int BROWSE_SUPPORTED_CONFIG = 6;
    private static final int BROWSE_MUSIC_CONFIG = 172_183_029;
    private static final int MUSIC_PAGE_TYPE = 1;
    private static final int PAGE_TYPE_PROFILE = 5;

    private static final int WATCH_SUPPORTED_CONFIG = 136_656_028;
    private static final int WATCH_MUSIC_CONFIG = 136_657_325;
    private static final int MUSIC_VIDEO_TYPE = 2;
    private static final int VIDEO_TYPE_OFFICIAL_MUSIC_VIDEO = 2;
    private static final int VIDEO_TYPE_USER_GENERATED = 3;
    private static final int VIDEO_TYPE_UPLOADED_TRACK = 6;

    enum ResultCategory {
        TOP_RESULT("search_shelf_top_result_title"),
        SONGS("library_songs_shelf_title"),
        ALBUMS("library_albums_shelf_title"),
        ARTISTS("library_artists_shelf_title"),
        PLAYLISTS("library_playlists_shelf_title"),
        VIDEOS("morphe_videos"),
        PODCASTS("offline_podcasts_shelf_title"),
        EPISODES("library_episodes_shelf_title"),
        UPLOADED_SONGS("morphe_music_android_auto_uploaded_songs"),
        UPLOADED_ALBUMS("morphe_music_android_auto_uploaded_albums"),
        UPLOADED_ARTISTS("morphe_music_android_auto_uploaded_artists"),
        OTHER("morphe_music_android_auto_other_results");

        final String titleResource;
        ResultCategory(String titleResource) { this.titleResource = titleResource; }
    }

    /** Keeps the catalog media type with the command so voice playback can reuse typed search results. */
    record SearchResult(String title, String subtitle, String artworkUrl, byte[] playCommandBytes,
                        boolean preservePlaybackCommand, ResultCategory category, boolean topResult) {
        @Nullable
        String mediaId() {
            return MusicBrowser.playbackMediaId(playCommandBytes, preservePlaybackCommand);
        }

        boolean isMix() {
            return category == ResultCategory.PLAYLISTS && new ProtoMessage(playCommandBytes)
                    .messageField(WATCH_PLAYLIST).stringField(PLAYLIST_ID).startsWith(MusicBrowser.RADIO_PLAYLIST_PREFIX);
        }

        ResultCategory section() {
            return topResult ? ResultCategory.TOP_RESULT : category;
        }
    }

    static List<SearchResult> parseSearchResults(PageContents contents, boolean uploaded) {
        if (hasNoContents(contents)) {
            String requestedTabId = uploaded ? UPLOADS_TAB_ID : CATALOG_TAB_ID;
            boolean hasCatalogTab = false;
            boolean hasUploadsTab = false;
            TabRenderer resultsTab = null;
            for (var wrapper : contents.getTabbedSearchResultsRenderer().getTabsList()) {
                var tab = wrapper.getTabRenderer();
                String id = tab.getTabIdentifier();
                hasCatalogTab |= CATALOG_TAB_ID.equals(id);
                hasUploadsTab |= UPLOADS_TAB_ID.equals(id);
                if (!id.isEmpty() && !requestedTabId.equals(id)) continue;
                if (hasNoContents(tab.getContent())) continue;
                // Without tab IDs, prefer the selected tab.
                if (resultsTab == null || (tab.getSelected() && !resultsTab.getSelected())) {
                    resultsTab = tab;
                }
            }
            // Accounts without uploads omit that tab from an otherwise valid search response.
            if (uploaded && hasCatalogTab && !hasUploadsTab) return Collections.emptyList();
            if (resultsTab == null) throw new IllegalArgumentException("Unrecognized search contents");
            contents = resultsTab.getContent();
        }
        // YTM shows a message instead of sections if nothing was found.
        if (contents.hasMessageRenderer()) return Collections.emptyList();
        return readSections(new ProtoMessage(contents.getSectionListRenderer().toByteArray()));
    }

    private static boolean hasNoContents(PageContents contents) {
        return !contents.hasSectionListRenderer() && !contents.hasMessageRenderer();
    }

    static String uploadedSearchParams(PageContents contents) {
        for (var wrapper : contents.getTabbedSearchResultsRenderer().getTabsList()) {
            var tab = wrapper.getTabRenderer();
            if (UPLOADS_TAB_ID.equals(tab.getTabIdentifier())) return tab.getEndpoint().getSearchEndpoint().getParams();
        }
        return "";
    }

    private enum ResultLayout { ROW, TOP_ROW, TOP_CARD }

    private static List<SearchResult> readSections(ProtoMessage sectionList) {
        List<SearchResult> results = new ArrayList<>();
        for (ProtoMessage sectionRenderer : sectionList.repeatedMessageField(SECTION_LIST_CONTENTS)) {
            for (ProtoMessage childRenderer : sectionRenderer.messageField(MUSIC_SHELF).repeatedMessageField(MUSIC_SHELF_CONTENTS))
                addShelfSearchResult(results, childRenderer.messageField(SHELF_ITEM));
            for (ProtoMessage childRenderer : sectionRenderer.messageField(ITEM_SECTION).repeatedMessageField(ITEM_SECTION_CONTENTS)) {
                ProtoMessage model = childRenderer.messagePath(ELEMENT, NEW_ELEMENT, ELEMENT_TYPE, COMPONENT_TYPE, COMPONENT_MODEL);
                for (ProtoMessage row : model.messageField(RESULT_ROWS)
                        .repeatedMessageField(RESULT_ROWS_ITEMS)) {
                    addSearchRow(results, row, ResultLayout.ROW);
                }
                ProtoMessage topResult = model.messagePath(TOP_RESULT, TOP_RESULT_CONTENT);
                addSearchRow(results, topResult.messageField(TOP_RESULT_PRIMARY), ResultLayout.TOP_CARD);
                for (ProtoMessage row : topResult.repeatedMessageField(TOP_RESULT_RELATED))
                    addSearchRow(results, row, ResultLayout.ROW);
                // Some responses carry top result cards and related rows in this component list.
                for (ProtoMessage component : topResult.repeatedMessageField(TOP_RESULT_COMPONENTS)) {
                    addSearchRow(results, component.messageField(TOP_RESULT_CARD), ResultLayout.TOP_CARD);
                    addSearchRow(results, component.messageField(TOP_RESULT_RELATED_ROW), ResultLayout.ROW);
                }
                // Compact cards also carry collections such as Listen again.
                // An empty header groups the rows under Top result for display.
                // A nonempty header keeps each row in its own category.
                ProtoMessage card = model.messagePath(COMPACT_RESULT_CARD, COMPACT_RESULT_CONTENT);
                ResultLayout layout = card.messageField(COMPACT_RESULT_HEADER).stringField(TEXT_CONTENT).isEmpty()
                        ? ResultLayout.TOP_ROW : ResultLayout.ROW;
                for (ProtoMessage row : card.repeatedMessageField(COMPACT_RESULT_ROWS))
                    addSearchRow(results, row, layout);
            }
        }
        return Collections.unmodifiableList(results);
    }

    private static void addShelfSearchResult(List<SearchResult> results, ProtoMessage renderer) {
        String title = textRuns(renderer.messageField(SHELF_ITEM_TITLE));
        ProtoMessage tapCommand = renderer.messageField(SHELF_ITEM_TAP);
        boolean tapStartsPlayback = isPlayable(tapCommand);
        if (title.isEmpty() || (!tapStartsPlayback && tapCommand.messageField(BROWSE).isEmpty())) return;
        String artworkUrl = artwork(renderer.messagePath(SHELF_ITEM_IMAGE, THUMBNAIL, THUMBNAIL_CONTENTS));
        String subtitle = textRuns(renderer.messageField(SHELF_ITEM_SUBTITLE));
        ResultCategory category = resultCategory(tapCommand);
        ProtoMessage menu = renderer.messagePath(SHELF_ITEM_MENU, MENU);
        ProtoMessage playCommand = playCommand(tapCommand, menu, renderer, false);
        subtitle = podcastSubtitle(menu, category, subtitle);
        addSearchResult(results, title, subtitle, artworkUrl, tapCommand, playCommand, category, false);
    }

    private static void addSearchRow(List<SearchResult> results, ProtoMessage renderer, ResultLayout layout) {
        boolean topCard = layout == ResultLayout.TOP_CARD;
        String title = renderer.stringField(RESULT_TITLE);
        ProtoMessage tapCommand = renderer.messagePath(topCard ? TOP_RESULT_TAP : RESULT_TAP, INNERTUBE_COMMAND);
        boolean tapStartsPlayback = isPlayable(tapCommand);
        if (title.isEmpty() || (!tapStartsPlayback && tapCommand.messageField(BROWSE).isEmpty())) return;
        String artworkUrl = artwork(renderer.messagePath(RESULT_IMAGE, IMAGE_CONTENT));
        String subtitle = renderer.stringField(RESULT_SUBTITLE);
        ResultCategory category = resultCategory(tapCommand);
        ProtoMessage menu = tapStartsPlayback ? ProtoMessage.EMPTY : renderer.messagePath(
                topCard ? TOP_RESULT_MENU : RESULT_MENU, INNERTUBE_COMMAND, MENU_ENDPOINT, MENU_CONTENT, MENU);
        ProtoMessage playCommand = playCommand(tapCommand, menu, renderer, topCard);
        if (!tapStartsPlayback) subtitle = podcastSubtitle(menu, category, subtitle);
        if (category == ResultCategory.EPISODES) subtitle = episodeSubtitle(renderer, subtitle);
        addSearchResult(results, title, subtitle, artworkUrl, tapCommand, playCommand, category, layout != ResultLayout.ROW);
    }

    private static void addSearchResult(List<SearchResult> results, String title, String subtitle, String artworkUrl,
                                      ProtoMessage tapCommand, ProtoMessage playCommand,
                                      ResultCategory category, boolean groupAsTopResult) {
        boolean podcast = category == ResultCategory.PODCASTS;
        if (!isPlayable(playCommand) && podcast) {
            String browseId = tapCommand.messageField(BROWSE).stringField(BROWSE_ID);
            playCommand = new ProtoMessage(MusicBrowser.orderedPlaylistCommand(browseId.substring(4), false));
        }
        boolean uploadedCollection = category == ResultCategory.UPLOADED_ALBUMS
                || category == ResultCategory.UPLOADED_ARTISTS;
        if (uploadedCollection) playCommand = new ProtoMessage(MusicBrowser.orderedPlaylistCommand(
                playCommand.messageField(WATCH_PLAYLIST).stringField(PLAYLIST_ID), true));
        results.add(new SearchResult(title, subtitle, artworkUrl,
                playCommand.serializedBytes(), isPlayable(tapCommand) || podcast || uploadedCollection,
                category, groupAsTopResult));
    }

    private static String podcastSubtitle(ProtoMessage menu, ResultCategory category, String subtitle) {
        if (category != ResultCategory.PODCASTS && category != ResultCategory.EPISODES) return subtitle;
        String creator = menuSubtitle(menu);
        if (creator.isEmpty()) return subtitle;
        return category == ResultCategory.PODCASTS || subtitle.isEmpty() ? creator : subtitle + " • " + creator;
    }

    private static ResultCategory resultCategory(ProtoMessage tapCommand) {
        String browseId = tapCommand.messageField(BROWSE).stringField(BROWSE_ID);
        if (browseId.startsWith("FEmusic_library_privately_owned_release_detail")) return ResultCategory.UPLOADED_ALBUMS;
        if (browseId.startsWith("FEmusic_library_privately_owned_artist")) return ResultCategory.UPLOADED_ARTISTS;
        if (browseId.startsWith("MPRE")) return ResultCategory.ALBUMS;
        if (browseId.startsWith("MPSP")) return ResultCategory.PODCASTS;
        if (browseId.startsWith("UC")) {
            // Artist and profile pages share the UC prefix; the page type distinguishes them.
            long pageType = tapCommand.messagePath(BROWSE, BROWSE_SUPPORTED_CONFIG, BROWSE_MUSIC_CONFIG).varintField(MUSIC_PAGE_TYPE);
            return pageType == PAGE_TYPE_PROFILE ? ResultCategory.OTHER : ResultCategory.ARTISTS;
        }
        if (browseId.startsWith("VL")) return ResultCategory.PLAYLISTS;
        if (browseId.startsWith("MPED")) return ResultCategory.EPISODES;
        ProtoMessage watchCommand = tapCommand.messageField(WATCH);
        if (!watchCommand.isEmpty()) {
            // YTM uses a Watch command to play either a song or a video; MusicVideoType chooses the category heading.
            long videoType = watchCommand.messagePath(WATCH_SUPPORTED_CONFIG, WATCH_MUSIC_CONFIG).varintField(MUSIC_VIDEO_TYPE);
            if (videoType == VIDEO_TYPE_UPLOADED_TRACK) return ResultCategory.UPLOADED_SONGS;
            return videoType == VIDEO_TYPE_OFFICIAL_MUSIC_VIDEO || videoType == VIDEO_TYPE_USER_GENERATED
                    ? ResultCategory.VIDEOS : ResultCategory.SONGS;
        }
        return ResultCategory.OTHER;
    }

}
