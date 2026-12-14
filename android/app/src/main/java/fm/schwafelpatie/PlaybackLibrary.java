package fm.schwafelpatie;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.LibraryResult;
import androidx.media3.session.MediaConstants;
import androidx.media3.session.MediaLibraryService.LibraryParams;
import androidx.media3.session.MediaLibraryService.MediaLibrarySession;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSession.ControllerInfo;
import androidx.media3.session.SessionError;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;

import org.json.JSONException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@UnstableApi
final class PlaybackLibrary implements MediaLibrarySession.Callback {
    private static final String ROOT = "library:root";
    private static final String LATEST = "library:latest";
    private static final String ALBUMS = "library:albums";
    private static final String TRACKS = "library:tracks";
    private static final String ALBUM_PREFIX = "library:album:";

    private static final String CONTENT_STYLE_SUPPORTED =
            "android.media.browse.CONTENT_STYLE_SUPPORTED";
    private static final String CONTENT_STYLE_GROUP_TITLE_HINT =
            "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT";

    private static final long REFRESH_INTERVAL_MS = 300_000L;
    private static final long RETRY_INTERVAL_MS = 15_000L;
    private static final int FEATURED_LIMIT = 12;

    private final Context context;
    private final ListeningExecutorService worker =
            MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
    private final ExecutorService refresher = Executors.newSingleThreadExecutor();
    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
    private volatile Catalog catalog;
    private volatile long nextRefresh;

    PlaybackLibrary(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(
            MediaLibrarySession session, ControllerInfo browser, LibraryParams params) {
        Bundle extras = new Bundle();
        extras.putBoolean(CONTENT_STYLE_SUPPORTED, true);
        extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM);
        extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM);
        extras.putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true);
        extras.putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true);
        LibraryParams rootParams = new LibraryParams.Builder().setExtras(extras).build();
        MediaItem rootItem = folder(
                ROOT,
                Catalog.STATION_NAME,
                null,
                ArtworkLoader.fallbackUri(context),
                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                null);
        return Futures.immediateFuture(LibraryResult.ofItem(rootItem, rootParams));
    }

    @Override
    public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(
            MediaLibrarySession session, ControllerInfo browser, String parentId,
            int page, int pageSize, LibraryParams params) {
        if (page < 0 || pageSize <= 0) {
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE));
        }
        if (ROOT.equals(parentId)) {
            Bundle albumGridExtras = new Bundle();
            albumGridExtras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM);
            albumGridExtras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM);

            ImmutableList<MediaItem> tabs = ImmutableList.of(
                    folder(LATEST, "Aktuell", null,
                            ArtworkLoader.resourceUri(context, R.drawable.ic_auto_latest),
                            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, null),
                    folder(ALBUMS, "Alben", null,
                            ArtworkLoader.resourceUri(context, R.drawable.ic_auto_albums),
                            MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, albumGridExtras),
                    folder(TRACKS, "Titel", null,
                            ArtworkLoader.resourceUri(context, R.drawable.ic_auto_tracks),
                            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, null));
            return Futures.immediateFuture(paginate(tabs, page, pageSize, params));
        }
        return worker.submit(() -> {
            Catalog loaded = loadCatalog();
            if (loaded == null) return LibraryResult.ofError(SessionError.ERROR_IO);
            List<MediaItem> children = buildChildren(loaded, parentId);
            return paginate(children, page, pageSize, params);
        });
    }

    @Override
    public ListenableFuture<LibraryResult<MediaItem>> onGetItem(
            MediaLibrarySession session, ControllerInfo browser, String mediaId) {
        if (mediaId == null || mediaId.isEmpty()) {
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE));
        }
        return worker.submit(() -> {
            Catalog loaded = loadCatalog();
            if (loaded == null) return LibraryResult.ofError(SessionError.ERROR_IO);
            for (MediaItem track : loaded.tracks) {
                if (track.mediaId.equals(mediaId)) {
                    return LibraryResult.ofItem(browseTrack(track, null), null);
                }
            }
            return LibraryResult.ofError(SessionError.ERROR_BAD_VALUE);
        });
    }

    @Override
    public ListenableFuture<LibraryResult<Void>> onSearch(
            MediaLibrarySession session, ControllerInfo browser, String query, LibraryParams params) {
        String term = query == null ? "" : query.trim();
        return worker.submit(() -> {
            Catalog loaded = loadCatalog();
            if (loaded == null) return LibraryResult.ofError(SessionError.ERROR_IO);
            int count = searchTracks(loaded, term).size();
            session.notifySearchResultChanged(browser, query, count, params);
            return LibraryResult.ofVoid(params);
        });
    }

    @Override
    public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetSearchResult(
            MediaLibrarySession session, ControllerInfo browser, String query,
            int page, int pageSize, LibraryParams params) {
        if (page < 0 || pageSize <= 0) {
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE));
        }
        String term = query == null ? "" : query.trim();
        return worker.submit(() -> {
            Catalog loaded = loadCatalog();
            if (loaded == null) return LibraryResult.ofError(SessionError.ERROR_IO);
            List<MediaItem> matches = searchTracks(loaded, term);
            return paginate(matches, page, pageSize, params);
        });
    }

    @Override
    public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onSetMediaItems(
            MediaSession session, ControllerInfo controller, List<MediaItem> items,
            int startIndex, long startPositionMs) {
        if (controller.getUid() == android.os.Process.myUid() || items.isEmpty()) {
            return MediaLibrarySession.Callback.super.onSetMediaItems(
                    session, controller, items, startIndex, startPositionMs);
        }
        boolean shuffle = session.getPlayer().getShuffleModeEnabled();
        return worker.submit(() -> {
            Catalog loaded = loadCatalog();
            if (loaded == null) throw new IOException("Mediathek nicht verfügbar");
            int safeIndex = Math.max(0, Math.min(startIndex, items.size() - 1));
            MediaItem requested = items.get(safeIndex);
            List<MediaItem> queue = selectedTracks(loaded);
            String id = requested.mediaId;
            if (requested.requestMetadata.searchQuery != null) {
                MediaItem match = loaded.findTrack(requested.requestMetadata.searchQuery,
                        requested.requestMetadata.extras,
                        queue.get(HistoryPlayer.initialIndex(queue.size(), shuffle)));
                if (match == null) throw new IllegalArgumentException("Kein passender Titel");
                id = match.mediaId;
            }
            for (int index = 0; index < queue.size(); index++) {
                if (queue.get(index).mediaId.equals(id)) {
                    return new MediaSession.MediaItemsWithStartPosition(queue, index, startPositionMs);
                }
            }
            for (MediaItem track : loaded.tracks) {
                if (track.mediaId.equals(id)) {
                    List<MediaItem> withRequestedTrack = new ArrayList<>(queue);
                    withRequestedTrack.add(0, HistoryPlayer.finishOnce(track));
                    return new MediaSession.MediaItemsWithStartPosition(withRequestedTrack, 0, startPositionMs);
                }
            }
            throw new IllegalArgumentException("Unbekannter Titel: " + id);
        });
    }

    @Override
    public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onPlaybackResumption(
            MediaSession session, ControllerInfo controller, boolean isForPlayback) {
        if (!isForPlayback) return Futures.immediateFailedFuture(new UnsupportedOperationException());
        boolean shuffle = session.getPlayer().getShuffleModeEnabled();
        return worker.submit(() -> {
            Catalog loaded = loadCatalog();
            if (loaded == null) throw new IOException("Mediathek nicht verfügbar");
            List<MediaItem> queue = selectedTracks(loaded);
            int index = HistoryPlayer.initialIndex(queue.size(), shuffle);
            return new MediaSession.MediaItemsWithStartPosition(queue, index, C.TIME_UNSET);
        });
    }

    @Override
    public ListenableFuture<List<MediaItem>> onAddMediaItems(
            MediaSession session, ControllerInfo controller, List<MediaItem> items) {
        if (controller.getUid() == android.os.Process.myUid() || items.isEmpty()) {
            return MediaLibrarySession.Callback.super.onAddMediaItems(session, controller, items);
        }
        return Futures.immediateFailedFuture(new UnsupportedOperationException());
    }

    private List<MediaItem> buildChildren(Catalog loaded, String parentId) {
        List<MediaItem> children = new ArrayList<>();
        if (LATEST.equals(parentId)) {
            if (loaded.newest != null) {
                children.add(browseTrack(loaded.newest, "Neu"));
            }
            List<MediaItem> program = selectedTracks(loaded);
            int added = 0;
            for (MediaItem track : program) {
                if (loaded.newest != null && track.mediaId.equals(loaded.newest.mediaId)) continue;
                children.add(browseTrack(track, "Im Programm"));
                if (++added >= FEATURED_LIMIT) break;
            }
        } else if (ALBUMS.equals(parentId)) {
            Uri fallbackCover = ArtworkLoader.fallbackUri(context);
            Map<String, Integer> counts = new HashMap<>();
            Map<String, Uri> albumArt = new HashMap<>();
            for (MediaItem track : loaded.tracks) {
                String albumName = String.valueOf(track.mediaMetadata.albumTitle);
                counts.put(albumName, counts.getOrDefault(albumName, 0) + 1);
                Uri trackArt = track.mediaMetadata.artworkUri;
                if (trackArt != null && !ArtworkLoader.isLocalResource(trackArt)
                        && !albumArt.containsKey(albumName)) {
                    albumArt.put(albumName, trackArt);
                }
            }
            for (String album : loaded.albums) {
                int count = counts.getOrDefault(album, 0);
                String subtitle = count == 1 ? "1 Titel" : count + " Titel";
                Uri art = albumArt.getOrDefault(album, fallbackCover);
                children.add(folder(
                        ALBUM_PREFIX + album,
                        album,
                        subtitle,
                        art,
                        MediaMetadata.MEDIA_TYPE_ALBUM,
                        null));
            }
        } else if (TRACKS.equals(parentId)) {
            for (MediaItem track : loaded.tracks) {
                children.add(browseTrack(track, null));
            }
        } else if (parentId != null && parentId.startsWith(ALBUM_PREFIX)) {
            String albumName = parentId.substring(ALBUM_PREFIX.length());
            for (MediaItem track : loaded.tracks) {
                if (albumName.equals(String.valueOf(track.mediaMetadata.albumTitle))) {
                    children.add(browseTrack(track, null));
                }
            }
        }
        return children;
    }

    private List<MediaItem> searchTracks(Catalog loaded, String term) {
        String needle = term.toLowerCase(Locale.ROOT);
        List<MediaItem> matches = new ArrayList<>();
        for (MediaItem track : loaded.tracks) {
            String title = String.valueOf(track.mediaMetadata.title).toLowerCase(Locale.ROOT);
            String album = String.valueOf(track.mediaMetadata.albumTitle).toLowerCase(Locale.ROOT);
            if (needle.isEmpty() || title.contains(needle) || album.contains(needle)) {
                matches.add(browseTrack(track, null));
            }
        }
        return matches;
    }

    private static LibraryResult<ImmutableList<MediaItem>> paginate(
            List<MediaItem> items, int page, int pageSize, LibraryParams params) {
        long start = (long) page * pageSize;
        if (start >= items.size()) {
            return LibraryResult.ofItemList(ImmutableList.of(), params);
        }
        int end = (int) Math.min(start + pageSize, items.size());
        return LibraryResult.ofItemList(items.subList((int) start, end), params);
    }

    private List<MediaItem> selectedTracks(Catalog loaded) {
        return loaded.tracksIn(context.getSharedPreferences("player", Context.MODE_PRIVATE)
                .getStringSet("albums", Collections.emptySet()));
    }

    private Catalog loadCatalog() {
        Catalog current = catalog;
        if (current == null) {
            current = Catalog.readCached(context);
            if (current != null) catalog = current;
        }
        long now = SystemClock.elapsedRealtime();
        if (current != null) {
            if (now >= nextRefresh) scheduleBackgroundRefresh();
            return current;
        }
        if (now < nextRefresh) return null;
        try {
            Catalog refreshed = Catalog.refresh(context);
            catalog = refreshed;
            nextRefresh = SystemClock.elapsedRealtime() + REFRESH_INTERVAL_MS;
            return refreshed;
        } catch (IOException | JSONException | RuntimeException ignored) {
            nextRefresh = SystemClock.elapsedRealtime() + RETRY_INTERVAL_MS;
            return null;
        }
    }

    private void scheduleBackgroundRefresh() {
        if (!refreshInFlight.compareAndSet(false, true)) return;
        refresher.execute(() -> {
            try {
                catalog = Catalog.refresh(context);
                nextRefresh = SystemClock.elapsedRealtime() + REFRESH_INTERVAL_MS;
            } catch (IOException | JSONException | RuntimeException ignored) {
                nextRefresh = SystemClock.elapsedRealtime() + RETRY_INTERVAL_MS;
            } finally {
                refreshInFlight.set(false);
            }
        });
    }

    private static MediaItem folder(
            String id, String title, String subtitle, Uri artworkUri, int mediaType, Bundle extras) {
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .setTitle(title)
                .setDisplayTitle(title)
                .setArtist(Catalog.STATION_NAME)
                .setStation(Catalog.STATION_NAME)
                .setArtworkUri(artworkUri)
                .setMediaType(mediaType)
                .setIsBrowsable(true)
                .setIsPlayable(false);
        if (subtitle != null && !subtitle.isEmpty()) {
            metadata.setSubtitle(subtitle);
        }
        if (extras != null) {
            metadata.setExtras(extras);
        }
        return new MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(metadata.build())
                .build();
    }

    private static MediaItem browseTrack(MediaItem track, String groupTitle) {
        MediaMetadata.Builder metadata = track.mediaMetadata.buildUpon()
                .setIsBrowsable(false)
                .setIsPlayable(true);
        if (groupTitle != null && !groupTitle.isEmpty()) {
            Bundle extras = track.mediaMetadata.extras == null
                    ? new Bundle()
                    : new Bundle(track.mediaMetadata.extras);
            extras.putString(CONTENT_STYLE_GROUP_TITLE_HINT, groupTitle);
            metadata.setExtras(extras);
        }
        return new MediaItem.Builder()
                .setMediaId(track.mediaId)
                .setMediaMetadata(metadata.build())
                .build();
    }

    void close() {
        worker.shutdownNow();
        refresher.shutdownNow();
    }
}
