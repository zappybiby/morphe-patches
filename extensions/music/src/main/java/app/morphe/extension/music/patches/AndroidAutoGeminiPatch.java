/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.AndroidAutoPatch.BACKGROUND_EXECUTOR;
import static app.morphe.extension.music.patches.AndroidAutoPatch.REQUEST_TIMEOUT_MS;
import static app.morphe.extension.music.patches.AndroidAutoPatch.createPlaylistMediaId;
import static app.morphe.extension.music.patches.AndroidAutoPatch.findLibraryPlaylist;
import static app.morphe.extension.music.patches.AndroidAutoPatch.isAndroidAutoConnected;
import static app.morphe.extension.music.patches.AndroidAutoPatch.mainHandler;
import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.getPhoneSearchClient;
import static app.morphe.extension.music.patches.AndroidAutoSearchPatch.searchCatalog;

import android.os.Bundle;
import android.provider.MediaStore;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.AndroidAutoSearchPatch.PhoneSearchClient;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.ResultCategory;
import app.morphe.extension.music.patches.AndroidAutoSearchResponseParser.SearchResult;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/** Search music and playlists when YouTube Music would limit a Gemini request to podcasts. */
@SuppressWarnings("unused")
public final class AndroidAutoGeminiPatch {
    /** Plays the selected media ID through the session that received the voice request. */
    public interface VoicePlayback {
        void patch_playSearchResult(String mediaId, @Nullable Bundle extras);
    }

    private static final String GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox";
    // This ID always refers to the signed-in account's Liked Music.
    private static final String LIKED_MUSIC_PLAYLIST_ID = "LM";
    private static final String ANY_MEDIA_TYPE = "vnd.android.cursor.item/*";
    // Speech recognition sometimes spells Morphe phonetically.
    private static final Pattern SPOKEN_MORPHE_SUFFIX = Pattern.compile(
            " (?:on )?(?:(?:yt )?music )?mor(?:ph?|[bf])[ey]?(?: (?:yt )?music)?$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FEATURED_ARTISTS = Pattern.compile(" \\(feat\\. ([^()]+)\\)$", Pattern.CASE_INSENSITIVE);

    @Nullable
    private static CompletableFuture<String> pendingSearch;

    private AndroidAutoGeminiPatch() {}

    /**
     * Injection point. Gemini has already chosen YouTube Music as the player.
     * @return true to skip the native search, even if the catalog returns no match.
     */
    @MainThread
    public static boolean playFromSearch(VoicePlayback playback, @Nullable String query,
                                         @Nullable Bundle extras, @Nullable String callerPackage) {
        if (!GOOGLE_APP_PACKAGE.equals(callerPackage) || !isAndroidAutoConnected()) return false;

        try {
            // Cancel the old search even when YouTube Music will handle the new request.
            if (pendingSearch != null) {
                pendingSearch.cancel(false);
                pendingSearch = null;
            }
            VoiceSearch search = VoiceSearch.from(query, extras == null ? Bundle.EMPTY : extras);
            if (search == null || search.text().isEmpty()) return false;

            if (search.matchesPlaylistAlias("liked songs", "liked music")) {
                String mediaId = createPlaylistMediaId(LIKED_MUSIC_PLAYLIST_ID);
                if (mediaId == null) return false;
                playback.patch_playSearchResult(mediaId, extras);
                return true;
            }

            PhoneSearchClient client = getPhoneSearchClient();
            if (client == null) return false;

            Bundle playbackExtras = extras == null ? null : new Bundle(extras);
            var result = new CompletableFuture<String>();
            pendingSearch = result;
            // The catalog and any subsequent Library pages share one timeout.
            Runnable timeout = () -> result.cancel(false);
            mainHandler.postDelayed(timeout, REQUEST_TIMEOUT_MS);
            result.whenCompleteAsync((mediaId, error) -> {
                mainHandler.removeCallbacks(timeout);
                // A newer request can arrive while the result waits for the main thread.
                if (pendingSearch != result) return;
                pendingSearch = null;
                if (result.isCancelled()) return;
                if (error != null) Logger.printException(() -> "Could not resolve Gemini search", error);
                if (mediaId == null || client != getPhoneSearchClient() || !isAndroidAutoConnected()) return;
                try {
                    playback.patch_playSearchResult(mediaId, playbackExtras);
                } catch (Exception ex) {
                    Logger.printException(() -> "Could not play Gemini search result", ex);
                }
            }, Utils::runOnMainThread);
            BACKGROUND_EXECUTOR.execute(() -> searchCatalog(client, search.catalogQuery(), result,
                    items -> search.resolve(items, result)));
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "Could not handle Gemini search", ex);
            return false;
        }
    }

    /** Ordered from weakest to strongest. An explicit type such as "album" takes priority. */
    private enum VoiceMatch { NONE, TITLE, TOP_TITLE, TITLE_AND_DETAIL, TOP_TITLE_AND_DETAIL, MEDIA_TYPE }

    private record VoiceSearch(String text, @Nullable ResultCategory category, boolean hasExplicitName,
                               String artist, String album) {
        private VoiceSearch(String query, @Nullable ResultCategory category, String name, String artist, String album) {
            this(name.isEmpty() ? query : name, category, !name.isEmpty(), artist, album);
        }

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
                // Only infer an artist search when the query has no title.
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

        /** Include artist and album in the search, then check them separately against each result. */
        private String catalogQuery() {
            if (!hasExplicitName) return text;
            String query = text;
            if (!artist.isEmpty()) query += " " + artist;
            if (!album.isEmpty()) query += " " + album;
            return query;
        }

        private boolean isTextOnly() {
            return category == null && artist.isEmpty();
        }

        private boolean matchesPlaylistAlias(String... names) {
            if (category != ResultCategory.PLAYLISTS && !isTextOnly()) return false;
            for (String alias : names) if (matchesText(alias)) return true;
            return false;
        }

        /** Keep catalog order for ties within a category. A tie between categories is ambiguous. */
        private void resolve(List<SearchResult> results, CompletableFuture<String> playback) {
            // A public playlist can also be called "My Supermix".
            if (matchesPlaylistAlias("supermix", "super mix", "my supermix", "my super mix")) {
                playback.complete(findMix(results, item -> item.title().equalsIgnoreCase("My Supermix")));
                return;
            }

            VoiceMatch best = VoiceMatch.NONE;
            ResultCategory matchedCategory = null;
            String mediaId = null;
            for (SearchResult result : results) {
                // Prefer the artist's Start mix action over a playlist named "<artist> radio".
                if (isTextOnly() && result.category() == ResultCategory.ARTISTS
                        && matchesText(result.title() + " radio")) {
                    String radio = result.artistRadioMediaId();
                    if (radio != null) {
                        playback.complete(radio);
                        return;
                    }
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

            // Gemini can omit "playlist". Check saved playlists before settling for a lower-ranked title.
            final boolean checkLibrary = category == ResultCategory.PLAYLISTS
                    || (isTextOnly() && best.compareTo(VoiceMatch.TOP_TITLE) < 0);
            if (!checkLibrary) {
                playback.complete(mediaId);
                return;
            }

            // For a genre or mood, the suggested mix often has a different title.
            if (category == null && mediaId == null) mediaId = findMix(results, SearchResult::topResult);
            findLibraryPlaylist(this::matchesPlaylistTitle, playback, mediaId);
        }

        @Nullable
        private static String findMix(List<SearchResult> results, Predicate<SearchResult> matches) {
            for (SearchResult result : results) {
                if (matches.test(result) && result.isMix()) return result.mediaId();
            }
            return null;
        }

        private boolean matchesPlaylistTitle(String title) {
            if (hasExplicitName) return matchesText(title);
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
            // Gemini can split "Radiolab" into "Radio Lab". Only relax spacing for the top podcast.
            if (isTextOnly() && result.topResult() && result.category() == ResultCategory.PODCASTS) {
                String show = title.split(" \\| ", 2)[0];
                if (show.equalsIgnoreCase(subtitle + " Podcast")) show = subtitle;
                if (matchesText(show)) return VoiceMatch.TOP_TITLE;
                String spoken = SPOKEN_MORPHE_SUFFIX.matcher(text).replaceFirst("");
                if (spoken.replace(" ", "").equalsIgnoreCase(show.replace(" ", ""))) return VoiceMatch.TOP_TITLE;
            }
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
            final int remaining = text.length() - title.length();
            if (remaining < 0 || (hasExplicitName && !matchesText(title))) return VoiceMatch.NONE;
            boolean artistMatches = artist.isEmpty()
                    || (result.category() == ResultCategory.ARTISTS && artist.equalsIgnoreCase(title));
            boolean albumMatches = album.isEmpty();
            VoiceMatch titleMatch = result.topResult() ? VoiceMatch.TOP_TITLE : VoiceMatch.TITLE;
            VoiceMatch detailMatch = result.topResult() ? VoiceMatch.TOP_TITLE_AND_DETAIL : VoiceMatch.TITLE_AND_DETAIL;
            VoiceMatch match = hasExplicitName ? titleMatch : matchQuery(title, kind, titleMatch);
            // The subtitle can contain both the artist and album, separated by a bullet.
            for (String entry : subtitle.split(" • ")) {
                String detail = entry.trim();
                artistMatches |= artist.equalsIgnoreCase(detail);
                albumMatches |= album.equalsIgnoreCase(detail);
                if (hasExplicitName || match == VoiceMatch.MEDIA_TYPE) continue;
                if (detail.isEmpty() || detail.length() >= remaining) continue;
                VoiceMatch joined = matchQuery(title + " " + detail, kind, detailMatch);
                VoiceMatch by = matchQuery(title + " by " + detail, kind, detailMatch);
                if (joined.compareTo(match) > 0) match = joined;
                if (by.compareTo(match) > 0) match = by;
            }
            return artistMatches && albumMatches ? match : VoiceMatch.NONE;
        }

        private VoiceMatch matchQuery(String candidate, String kind, VoiceMatch exact) {
            if (matchesText(kind + " " + candidate) || matchesText("the " + kind + " " + candidate)
                    || matchesText(candidate + " " + kind)) return VoiceMatch.MEDIA_TYPE;
            return matchesText(candidate) ? exact : VoiceMatch.NONE;
        }

        /** Match the full title first so an app name inside a title is preserved. */
        private boolean matchesText(String candidate) {
            if (!text.regionMatches(true, 0, candidate, 0, candidate.length())) return false;
            return candidate.length() == text.length()
                    || SPOKEN_MORPHE_SUFFIX.matcher(text).region(candidate.length(), text.length()).matches();
        }
    }
}
