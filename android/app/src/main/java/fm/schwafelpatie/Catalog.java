package fm.schwafelpatie;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.AtomicFile;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@UnstableApi
final class Catalog {
    static final URI SITE = URI.create("https://mrschwafel.github.io/Schwafelpatie-FM/");
    static final String STATION_NAME = "Schwafelpatie FM";
    private static final String LEGACY_DEFAULT_COVER = "default-cover.jpg";
    private static final Object CACHE_LOCK = new Object();

    final List<MediaItem> tracks;
    final List<String> albums;
    final MediaItem newest;

    private Catalog(List<MediaItem> tracks, List<String> albums, MediaItem newest) {
        this.tracks = tracks;
        this.albums = albums;
        this.newest = newest;
    }

    static Catalog refresh(Context context) throws IOException, JSONException {
        HttpURLConnection connection = connect(SITE.resolve("catalog.json?t=" + System.currentTimeMillis()).toURL());
        connection.setUseCaches(false);
        connection.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
        connection.setRequestProperty("Pragma", "no-cache");
        String json;
        try (InputStream stream = connection.getInputStream()) {
            json = readJson(stream);
        } finally {
            connection.disconnect();
        }
        Catalog catalog = parse(context, json);
        synchronized (CACHE_LOCK) {
            AtomicFile cache = catalogFile(context);
            FileOutputStream output = null;
            try {
                output = cache.startWrite();
                output.write(json.getBytes(StandardCharsets.UTF_8));
                cache.finishWrite(output);
            } catch (IOException ignored) {
                if (output != null) cache.failWrite(output);
            }
        }
        return catalog;
    }

    static Catalog readCached(Context context) {
        synchronized (CACHE_LOCK) {
            try (InputStream input = catalogFile(context).openRead()) {
                return parse(context, readJson(input));
            } catch (IOException | JSONException | IllegalArgumentException ignored) {
                return null;
            }
        }
    }

    private static AtomicFile catalogFile(Context context) {
        return new AtomicFile(new File(context.getCacheDir(), "catalog.json"));
    }

    private static String readJson(InputStream stream) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        StringBuilder json = new StringBuilder();
        for (String line; (line = reader.readLine()) != null; ) json.append(line);
        return json.toString();
    }

    private static Catalog parse(Context context, String json) throws IOException, JSONException {
        JSONObject catalog = new JSONObject(json);
        JSONArray songs = catalog.getJSONArray("allSongs");
        JSONObject newestSong = catalog.optJSONObject("newestSong");
        String newestKey = newestSong == null ? "" : newestSong.optString("key");
        Uri fallbackCover = ArtworkLoader.fallbackUri(context);
        MediaItem newest = null;
        List<MediaItem> tracks = new ArrayList<>(songs.length());
        for (int index = 0; index < songs.length(); index++) {
            JSONObject song = songs.getJSONObject(index);
            Uri file = asset(song.getString("file"));
            String version = song.optString("version");
            if (!version.isEmpty()) file = file.buildUpon().appendQueryParameter("v", version).build();
            String title = cleanText(song.optString("title"), "Unbekannter Titel");
            String album = cleanText(song.optString("album"), STATION_NAME);
            String artist = cleanText(song.optString("artist"), STATION_NAME);
            Uri cover = resolveCover(song.optString("cover"), fallbackCover);
            MediaMetadata metadata = new MediaMetadata.Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setSubtitle(album)
                    .setAlbumTitle(album)
                    .setArtist(artist)
                    .setAlbumArtist(STATION_NAME)
                    .setStation(STATION_NAME)
                    .setArtworkUri(cover)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build();
            MediaItem item = new MediaItem.Builder()
                    .setMediaId(song.getString("key"))
                    .setUri(file)
                    .setRequestMetadata(new MediaItem.RequestMetadata.Builder().setMediaUri(file).build())
                    .setMimeType(MimeTypes.AUDIO_MPEG)
                    .setMediaMetadata(metadata)
                    .build();
            tracks.add(item);
            if (item.mediaId.equals(newestKey)) newest = item;
        }
        if (tracks.isEmpty()) throw new IOException("Leere Mediathek");

        JSONArray albumKeys = catalog.getJSONArray("albumKeys");
        List<String> albums = new ArrayList<>(albumKeys.length());
        for (int index = 0; index < albumKeys.length(); index++) albums.add(albumKeys.getString(index));
        return new Catalog(tracks, albums, newest);
    }

    private static String cleanText(String value, String fallback) {
        if (value == null) return fallback;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    private static Uri resolveCover(String rawCover, Uri fallbackCover) {
        if (rawCover == null) return fallbackCover;
        String trimmed = rawCover.trim();
        if (trimmed.isEmpty() || isLegacyDefaultCover(trimmed)) return fallbackCover;
        try {
            return asset(trimmed);
        } catch (IOException | IllegalArgumentException ignored) {
            return fallbackCover;
        }
    }

    private static boolean isLegacyDefaultCover(String path) {
        String normalized = path.toLowerCase(Locale.ROOT);
        int query = normalized.indexOf('?');
        if (query >= 0) normalized = normalized.substring(0, query);
        return normalized.equals(LEGACY_DEFAULT_COVER)
                || normalized.endsWith("/" + LEGACY_DEFAULT_COVER);
    }

    List<MediaItem> tracksIn(Set<String> selected) {
        if (selected.isEmpty()) return tracks;
        List<MediaItem> matches = new ArrayList<>();
        for (MediaItem track : tracks) {
            if (selected.contains(String.valueOf(track.mediaMetadata.albumTitle))) matches.add(track);
        }
        return matches.isEmpty() ? tracks : matches;
    }

    MediaItem findTrack(String query, Bundle extras, MediaItem defaultTrack) {
        String title = extras == null ? "" : extras.getString(MediaStore.EXTRA_MEDIA_TITLE, "");
        String album = extras == null ? "" : extras.getString(MediaStore.EXTRA_MEDIA_ALBUM, "");
        for (MediaItem track : tracks) {
            if ((!title.isEmpty() || !album.isEmpty())
                    && (title.isEmpty() || title.equalsIgnoreCase(String.valueOf(track.mediaMetadata.title)))
                    && (album.isEmpty() || album.equalsIgnoreCase(String.valueOf(track.mediaMetadata.albumTitle)))) {
                return track;
            }
        }
        String term = query.trim().toLowerCase(Locale.ROOT);
        if (term.isEmpty() || term.equals("schwafelpatie fm")) return defaultTrack;
        for (MediaItem track : tracks) {
            if (term.equalsIgnoreCase(String.valueOf(track.mediaMetadata.title))) return track;
        }
        for (MediaItem track : tracks) {
            if (String.valueOf(track.mediaMetadata.title).toLowerCase(Locale.ROOT).contains(term)
                    || String.valueOf(track.mediaMetadata.albumTitle).toLowerCase(Locale.ROOT).contains(term)) {
                return track;
            }
        }
        return null;
    }

    static HttpURLConnection connect(URL url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(6_000);
        connection.setReadTimeout(8_000);
        return connection;
    }

    private static Uri asset(String path) throws IOException {
        URI resolved = SITE.resolve(path).normalize();
        if (!resolved.toString().startsWith(SITE.toString())) {
            throw new IOException("Ungültiger Medienpfad");
        }
        return Uri.parse(resolved.toString());
    }
}
