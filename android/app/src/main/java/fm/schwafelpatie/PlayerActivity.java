package fm.schwafelpatie;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.SearchManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SearchView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSourceBitmapLoader;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@UnstableApi
public final class PlayerActivity extends Activity {
    private static final int ACCENT = 0xffF5A623;
    private static final int ACCENT_DIM = 0xffB87314;
    private static final int SIGNAL = 0xff22E6C3;
    private static final int INK = 0xffF3F6FC;
    private static final int MUTED = 0xff94A3B8;
    private static final int DISABLED = 0xff526079;
    private static final int BACKGROUND = 0xff0B0E14;
    private static final int SURFACE = 0xff121722;
    private static final int RAISED = 0xff1A2130;
    private static final int BORDER = 0xff252E42;
    private static final int RIPPLE = 0x33F5A623;
    private static final int SEEK_STEPS = 1000;
    private static final String SEBI_HYMN = "sebi-ist-schuld-die-hymne-des-gescheiterten-fortschritts";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final LruCache<Uri, Bitmap> artworkCache = new LruCache<>(8 * 1024 * 1024) {
        @Override protected int sizeOf(Uri uri, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final Map<Uri, List<ImageView>> artworkRequests = new HashMap<>();
    private DataSourceBitmapLoader artworkLoader;
    private Catalog catalog;
    private SharedPreferences preferences;
    private Set<String> selectedAlbums;
    private boolean loadingCatalog;
    private boolean catalogRefreshFailed;
    private boolean scrubbing;
    private ListenableFuture<MediaController> connection;
    private MediaController player;
    private TextView status, track, album, elapsed, durationLabel, catalogStatus, homeCatalogStatus, resultCount;
    private TextView miniTrack, miniAlbum;
    private GradientDrawable statusDot;
    private ImageView cover, miniCover;
    private View miniPlayer;
    private SeekBar seek;
    private ImageButton play, previous, next, shuffle, repeat, share, miniPlay;
    private Button albums, retry, sebiSoundtrack, libraryButton;
    private SongRow newest;
    private Dialog libraryDialog;
    private LibraryAdapter libraryAdapter;
    private String searchQuery = "";
    private MediaItem sebiSong, displayedSong;
    private Bundle voiceRequest;
    private String previewId;

    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onEvents(Player source, Player.Events events) {
            render();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!scrubbing) renderPosition();
            ui.postDelayed(this, 350);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(5_000)
                .setReadTimeoutMs(6_000)
                .setAllowCrossProtocolRedirects(true);
        artworkLoader = new DataSourceBitmapLoader.Builder(this)
                .setDataSourceFactory(new DefaultDataSource.Factory(this, httpFactory))
                .setMaximumOutputDimension(1024)
                .build();
        preferences = getSharedPreferences("player", MODE_PRIVATE);
        selectedAlbums = new HashSet<>(preferences.getStringSet("albums", Collections.emptySet()));
        setContentView(buildScreen());
        if (state == null) readVoiceRequest(getIntent());
        else voiceRequest = state.getBundle("voiceRequest");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        loadCatalog();
        readVoiceRequest(intent);
        playVoiceRequest();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBundle("voiceRequest", voiceRequest);
    }

    private void readVoiceRequest(Intent intent) {
        if (MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH.equals(intent.getAction())) {
            voiceRequest = intent.getExtras();
            if (voiceRequest == null) voiceRequest = Bundle.EMPTY;
        }
    }

    private void playVoiceRequest() {
        if (voiceRequest == null || player == null) return;
        if (catalog == null && loadingCatalog) return;
        String query = voiceRequest.getString(SearchManager.QUERY, "");
        MediaItem match = null;
        if (catalog != null) {
            List<MediaItem> queue = catalog.tracksIn(selectedAlbums);
            match = catalog.findTrack(query, voiceRequest, queue.get(initialIndex(queue)));
        }
        if (match == null && loadingCatalog) return;
        voiceRequest = null;
        if (match != null) playLibrarySong(match);
        else Toast.makeText(this, "Kein passender Titel verfügbar.", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onStart() {
        super.onStart();
        loadCatalog();
        SessionToken token = new SessionToken(this, new ComponentName(this, PlaybackService.class));
        ListenableFuture<MediaController> future = new MediaController.Builder(this, token).buildAsync();
        connection = future;
        future.addListener(() -> {
            if (connection != future) return;
            try {
                player = future.get();
                player.addListener(listener);
                syncQueue();
                playVoiceRequest();
                render();
            } catch (Exception error) {
                status.setText("Player konnte nicht gestartet werden.");
            }
        }, ui::post);
        ui.post(tick);
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(tick);
        if (player != null) player.removeListener(listener);
        player = null;
        if (connection != null) MediaController.releaseFuture(connection);
        connection = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        libraryDialog.dismiss();
        network.shutdownNow();
        super.onDestroy();
    }

    private void loadCatalog() {
        if (loadingCatalog) return;
        loadingCatalog = true;
        render();
        network.execute(() -> {
            Catalog cached = Catalog.readCached(this);
            if (cached != null) {
                ui.post(() -> {
                    if (!isDestroyed() && catalog == null) applyCatalog(cached);
                });
            }
            Catalog loaded = null;
            try {
                loaded = Catalog.refresh(this);
            } catch (Exception ignored) {
                // Keep using the last catalog until the next successful refresh.
            }
            Catalog result = loaded;
            ui.post(() -> {
                if (isDestroyed()) return;
                loadingCatalog = false;
                catalogRefreshFailed = result == null;
                if (result != null) applyCatalog(result);
                else {
                    playVoiceRequest();
                    render();
                }
            });
        });
    }

    private void applyCatalog(Catalog result) {
        catalog = result;
        sebiSong = null;
        for (MediaItem item : catalog.tracks) {
            if (SEBI_HYMN.equals(item.mediaId)) {
                sebiSong = item;
                break;
            }
        }
        syncQueue();
        playVoiceRequest();
        render();
    }

    private void saveAlbums(Set<String> selection) {
        selectedAlbums = selection.size() == catalog.albums.size() ? Collections.emptySet() : selection;
        previewId = null;
        preferences.edit().putStringSet("albums", selectedAlbums).apply();
    }

    private void chooseAlbum() {
        String[] options = catalog.albums.toArray(new String[0]);
        Set<String> selection = new HashSet<>(selectedAlbums);
        selection.retainAll(catalog.albums);
        boolean[] checked = new boolean[options.length];
        for (int index = 0; index < options.length; index++) checked[index] = selection.contains(options[index]);
        new AlertDialog.Builder(this)
                .setTitle("Alben zum Hören auswählen")
                .setMultiChoiceItems(options, checked, (dialog, index, enabled) -> {
                    if (enabled) selection.add(options[index]);
                    else selection.remove(options[index]);
                })
                .setNegativeButton("Abbrechen", null)
                .setNeutralButton("Alle Alben", (dialog, button) -> applyAlbums(Collections.emptySet()))
                .setPositiveButton("Übernehmen", (dialog, button) -> applyAlbums(selection))
                .show();
    }

    private void applyAlbums(Set<String> selection) {
        saveAlbums(selection);
        syncQueue();
        render();
    }

    private void syncQueue() {
        if (catalog == null || player == null || player.getCurrentMediaItem() == null) return;
        List<MediaItem> queue = new ArrayList<>(catalog.tracksIn(selectedAlbums));
        MediaItem current = player.getCurrentMediaItem();
        int index = indexOf(queue, current.mediaId);
        long position = player.getCurrentPosition();
        if (index < 0) {
            if (player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_ENDED) {
                queue.add(0, HistoryPlayer.finishOnce(current));
            } else {
                position = 0;
            }
            index = 0;
        }
        if (queue.size() == player.getMediaItemCount()) {
            boolean same = true;
            for (int i = 0; i < queue.size(); i++) {
                MediaItem existing = player.getMediaItemAt(i);
                MediaItem candidate = queue.get(i);
                if (!candidate.mediaId.equals(existing.mediaId) || !candidate.requestMetadata.equals(existing.requestMetadata)
                        || !candidate.mediaMetadata.equals(existing.mediaMetadata)
                        || HistoryPlayer.isFinishing(candidate) != HistoryPlayer.isFinishing(existing)) {
                    same = false;
                    break;
                }
            }
            if (same) return;
        }
        player.setMediaItems(queue, index, position);
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
    }

    private int indexOf(List<MediaItem> queue, String key) {
        for (int index = 0; index < queue.size(); index++) {
            if (key.equals(queue.get(index).mediaId)) return index;
        }
        return -1;
    }

    private void playLibrarySong(MediaItem item) {
        if (item == null) return;
        List<MediaItem> queue = catalog.tracksIn(selectedAlbums);
        int index = indexOf(queue, item.mediaId);
        if (index < 0) {
            queue = new ArrayList<>(queue);
            queue.add(0, HistoryPlayer.finishOnce(item));
            index = 0;
        }
        start(queue, index);
    }

    private void playSebiSoundtrack() {
        if (sebiSong == null) return;
        saveAlbums(Collections.singleton(String.valueOf(sebiSong.mediaMetadata.albumTitle)));
        playLibrarySong(sebiSong);
        render();
    }

    private void start(List<MediaItem> queue, int index) {
        if (player == null || queue.isEmpty()) return;
        player.setMediaItems(queue, index, 0);
        player.prepare();
        player.play();
    }

    private int initialIndex(List<MediaItem> queue) {
        if (player == null || !player.getShuffleModeEnabled()) {
            previewId = null;
            return 0;
        }
        int index = previewId == null ? -1 : indexOf(queue, previewId);
        if (index < 0) {
            index = HistoryPlayer.initialIndex(queue.size(), true);
            previewId = queue.get(index).mediaId;
        }
        return index;
    }

    private void togglePlayback() {
        if (player == null) return;
        if (player.getMediaItemCount() == 0) {
            if (catalog != null) {
                List<MediaItem> queue = catalog.tracksIn(selectedAlbums);
                start(queue, initialIndex(queue));
            }
        } else if (player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_ENDED
                && player.getPlayerError() == null) {
            player.pause();
        } else {
            if (player.getPlaybackState() == Player.STATE_ENDED) player.seekToDefaultPosition();
            if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
            player.play();
        }
    }

    private void render() {
        boolean ready = player != null;
        boolean hasTrack = ready && player.getCurrentMediaItem() != null;
        boolean requested = hasTrack && player.getPlayWhenReady()
                && player.getPlaybackState() != Player.STATE_ENDED && player.getPlayerError() == null;
        play.setEnabled(ready && (catalog != null || hasTrack));
        play.setContentDescription(requested ? "Pausieren" : "Abspielen");
        int playIcon = requested ? R.drawable.ic_pause : R.drawable.ic_play;
        if (!Integer.valueOf(playIcon).equals(play.getTag())) {
            play.setImageResource(playIcon);
            play.setTag(playIcon);
        }
        previous.setEnabled(hasTrack && player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM));
        next.setEnabled(hasTrack && player.hasNextMediaItem());
        repeat.setEnabled(ready);
        shuffle.setEnabled(ready);
        if (ready) {
            repeat.setSelected(player.getRepeatMode() == Player.REPEAT_MODE_ONE);
            shuffle.setSelected(player.getShuffleModeEnabled());
        }
        albums.setEnabled(catalog != null);
        List<String> activeAlbums = new ArrayList<>();
        if (catalog != null) {
            for (String name : catalog.albums) if (selectedAlbums.contains(name)) activeAlbums.add(name);
        }
        albums.setText(activeAlbums.isEmpty() ? "Alle Alben" : activeAlbums.size() == 1
                ? activeAlbums.get(0) : activeAlbums.size() + " Alben ausgewählt");
        List<MediaItem> visible = catalog == null ? Collections.emptyList() : catalog.tracksIn(selectedAlbums);
        libraryButton.setText(visible.isEmpty() ? "Mediathek" : "Mediathek · " + visible.size()
                + (visible.size() == 1 ? " Song" : " Songs"));
        retry.setEnabled(!loadingCatalog);
        String refreshText = loadingCatalog ? "Mediathek wird aktualisiert …" : catalogRefreshFailed
                ? (catalog == null ? "Abruf fehlgeschlagen" : "Abruf fehlgeschlagen · gespeicherte Mediathek") : "";
        int refreshVisibility = loadingCatalog || catalogRefreshFailed ? View.VISIBLE : View.GONE;
        catalogStatus.setText(refreshText);
        catalogStatus.setVisibility(refreshVisibility);
        homeCatalogStatus.setText(refreshText);
        homeCatalogStatus.setVisibility(refreshVisibility);
        MediaItem latest = catalog == null ? null : catalog.newest;
        newest.setVisibility(latest != null ? View.VISIBLE : View.GONE);
        newest.setEnabled(ready && latest != null);
        sebiSoundtrack.setEnabled(ready && sebiSong != null);

        MediaItem item = hasTrack ? player.getCurrentMediaItem() : null;
        String currentId = item == null ? null : item.mediaId;
        if (latest != null) newest.bind(latest, latest.mediaId.equals(currentId));
        libraryAdapter.update(visible, currentId, ready);
        MediaItem displayed = item != null || visible.isEmpty() ? item : visible.get(initialIndex(visible));
        displayedSong = displayed;
        share.setEnabled(displayed != null);
        track.setText(displayed == null ? Catalog.STATION_NAME : displayed.mediaMetadata.title);
        album.setText(displayed == null ? "" : displayed.mediaMetadata.albumTitle);
        Uri displayedCover = displayed == null ? null : displayed.mediaMetadata.artworkUri;
        showArtwork(cover, displayedCover);
        if (miniPlayer != null) {
            miniPlayer.setVisibility(displayed != null ? View.VISIBLE : View.GONE);
            miniTrack.setText(displayed == null ? Catalog.STATION_NAME : displayed.mediaMetadata.title);
            miniAlbum.setText(displayed == null ? "" : displayed.mediaMetadata.albumTitle);
            showArtwork(miniCover, displayedCover);
            miniPlay.setEnabled(ready && (catalog != null || hasTrack));
            miniPlay.setContentDescription(requested ? "Pausieren" : "Abspielen");
            if (!Integer.valueOf(playIcon).equals(miniPlay.getTag())) {
                miniPlay.setImageResource(playIcon);
                miniPlay.setTag(playIcon);
            }
        }
        boolean playing = hasTrack && player.isPlaying();
        status.setTextColor(playing ? SIGNAL : MUTED);
        statusDot.setColor(playing ? SIGNAL : DISABLED);
        if (hasTrack && player.getPlayerError() != null) status.setText("Stream unterbrochen. Erneut auf Abspielen tippen.");
        else if (playing) status.setText("Wird abgespielt");
        else if (requested) status.setText("Stream wird geladen …");
        else if (hasTrack) status.setText("Pausiert");
        else if (loadingCatalog && catalog == null) status.setText("Mediathek wird geladen …");
        else if (catalog == null) status.setText("Mediathek konnte nicht geladen werden.");
        else status.setText("Bereit zur Wiedergabe");
        if (!scrubbing) renderPosition();
    }

    private void showArtwork(ImageView target, Uri uri) {
        if (Objects.equals(uri, target.getTag())) return;
        target.setTag(uri);
        target.setImageResource(R.drawable.ic_auto_cover);
        if (uri == null || ArtworkLoader.isLocalResource(uri)) return;
        Bitmap cached = artworkCache.get(uri);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }
        List<ImageView> waiting = artworkRequests.computeIfAbsent(uri, ignored -> new ArrayList<>());
        waiting.add(target);
        if (waiting.size() > 1) return;
        ListenableFuture<Bitmap> request = artworkLoader.loadBitmap(uri);
        request.addListener(() -> {
            List<ImageView> targets = artworkRequests.remove(uri);
            if (isDestroyed()) return;
            try {
                Bitmap result = Futures.getDone(request);
                artworkCache.put(uri, result);
                for (ImageView view : targets) if (uri.equals(view.getTag())) view.setImageBitmap(result);
            } catch (ExecutionException | CancellationException ignored) {
                // Keep the station icon when the cover cannot be loaded.
            }
        }, ui::post);
    }

    private void renderPosition() {
        long duration = player == null ? 0 : Math.max(0, player.getDuration());
        long position = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        seek.setEnabled(duration > 0 && player.isCurrentMediaItemSeekable());
        seek.setProgress(duration > 0 ? (int) (position * SEEK_STEPS / duration) : 0);
        showTime(position, duration);
    }

    private void showTime(long position, long duration) {
        elapsed.setText(formatTime(position));
        durationLabel.setText(formatTime(duration));
    }

    private String formatTime(long milliseconds) {
        long seconds = milliseconds / 1000;
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private ScrollView buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        applySafeInsets(getWindow(), scroll);
        Configuration config = getResources().getConfiguration();
        boolean wide = config.screenWidthDp >= 540 && config.screenHeightDp < 500;
        boolean largeCover = !wide && config.screenHeightDp >= 620 && config.fontScale <= 1.3f;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        body.setGravity(wide ? Gravity.CENTER_VERTICAL : Gravity.TOP);
        body.setPadding(dp(14), dp(12), dp(14), dp(12));
        int width = wide ? ViewGroup.LayoutParams.MATCH_PARENT : config.screenWidthDp >= 600
                ? dp(520) : ViewGroup.LayoutParams.MATCH_PARENT;
        scroll.addView(body, new ScrollView.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

        LinearLayout station = body;
        if (wide) {
            station = new LinearLayout(this);
            station.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams column = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            column.setMarginEnd(dp(12));
            body.addView(station, column);
        }

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_station);
        mark.setBackground(shape(RAISED, 10, BORDER));
        mark.setClipToOutline(true);
        LinearLayout.LayoutParams markSize = new LinearLayout.LayoutParams(dp(38), dp(38));
        markSize.setMarginEnd(dp(10));
        header.addView(mark, markSize);
        String name = "Schwafelpatie FM";
        SpannableString brand = new SpannableString(name);
        brand.setSpan(new ForegroundColorSpan(ACCENT), name.length() - 2, name.length(), 0);
        TextView heading = label("", 25, INK, true);
        heading.setText(brand);
        heading.setLetterSpacing(-.05f);
        header.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        station.addView(header);

        sebiSoundtrack = soundtrackButton();
        addWithTopMargin(station, sebiSoundtrack, 8);

        LinearLayout deck = new LinearLayout(this);
        deck.setOrientation(LinearLayout.VERTICAL);
        deck.setGravity(Gravity.CENTER_VERTICAL);
        deck.setBackground(shape(SURFACE, 18, BORDER));
        deck.setPadding(dp(12), dp(12), dp(12), dp(8));
        LinearLayout.LayoutParams deckSize = wide
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        if (!wide) deckSize.topMargin = dp(8);
        body.addView(deck, deckSize);

        cover = new ImageView(this);
        cover.setImageResource(R.drawable.ic_auto_cover);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackground(shape(RAISED, 12, BORDER));
        cover.setClipToOutline(true);
        LinearLayout details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);
        share = new ImageButton(this);
        share.setContentDescription("Song teilen");
        share.setPadding(0, 0, 0, 0);
        share.setScaleType(ImageView.ScaleType.CENTER);
        share.setImageResource(R.drawable.ic_share);
        share.setImageTintList(controlColors(INK));
        share.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape(RAISED, 10, BORDER), null));
        share.setOnClickListener(ignored -> shareCurrentSong());
        share.setOnLongClickListener(ignored -> copyCurrentSongLink());
        share.setEnabled(false);
        LinearLayout.LayoutParams shareSize = new LinearLayout.LayoutParams(dp(42), dp(42));
        shareSize.setMarginStart(dp(8));
        if (largeCover) {
            FrameLayout art = new FrameLayout(this) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int wMode = MeasureSpec.getMode(widthMeasureSpec);
                    int wSize = MeasureSpec.getSize(widthMeasureSpec);
                    int minH = getSuggestedMinimumHeight();
                    int width = wMode == MeasureSpec.UNSPECIFIED ? minH : wSize;
                    int hMode = MeasureSpec.getMode(heightMeasureSpec);
                    int hSize = MeasureSpec.getSize(heightMeasureSpec);
                    int height = hMode == MeasureSpec.EXACTLY ? hSize
                            : hMode == MeasureSpec.AT_MOST ? Math.min(minH, hSize) : minH;
                    setMeasuredDimension(width, height);
                    int side = Math.max(0, Math.min(width, height));
                    int exact = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY);
                    cover.measure(exact, exact);
                }
            };
            art.setMinimumHeight(dp(116));
            GradientDrawable ambientGlow = new GradientDrawable();
            ambientGlow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
            ambientGlow.setColors(new int[]{0x2E22E6C3, 0x1CF5A623, Color.TRANSPARENT});
            ambientGlow.setGradientRadius(dp(140));
            art.setBackground(ambientGlow);
            art.addView(cover, new FrameLayout.LayoutParams(0, 0, Gravity.CENTER));
            LinearLayout.LayoutParams artSize = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
            artSize.bottomMargin = dp(12);
            deck.addView(art, artSize);
            LinearLayout trackRow = new LinearLayout(this);
            trackRow.setGravity(Gravity.CENTER_VERTICAL);
            trackRow.addView(details, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            trackRow.addView(share, shareSize);
            deck.addView(trackRow);
        } else {
            LinearLayout nowPlaying = new LinearLayout(this);
            nowPlaying.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams artSize = new LinearLayout.LayoutParams(dp(56), dp(56));
            artSize.setMarginEnd(dp(10));
            nowPlaying.addView(cover, artSize);
            nowPlaying.addView(details, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            nowPlaying.addView(share, shareSize);
            deck.addView(nowPlaying);
        }
        LinearLayout state = new LinearLayout(this);
        state.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = shape(DISABLED, 4, Color.TRANSPARENT);
        ImageView dot = new ImageView(this);
        dot.setImageDrawable(statusDot);
        LinearLayout.LayoutParams dotSize = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotSize.setMarginEnd(dp(8));
        state.addView(dot, dotSize);
        status = label("", 11, MUTED, true);
        status.setAllCaps(true);
        status.setLetterSpacing(.11f);
        state.addView(status);
        details.addView(state);
        track = label("", 19, INK, true);
        track.setLetterSpacing(-.035f);
        track.setMaxLines(2);
        track.setEllipsize(TextUtils.TruncateAt.END);
        track.setPadding(0, dp(3), 0, 0);
        album = label("", 13, MUTED, false);
        album.setSingleLine(true);
        album.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(track);
        details.addView(album);

        seek = new SeekBar(this);
        seek.setMax(SEEK_STEPS);
        seek.setContentDescription("Wiedergabeposition");
        seek.setPadding(dp(4), 0, dp(4), 0);
        seek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { scrubbing = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                scrubbing = false;
                seekTo(bar.getProgress());
            }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser || player == null || player.getDuration() <= 0) return;
                if (scrubbing) showTime(player.getDuration() * value / SEEK_STEPS, player.getDuration());
                else seekTo(value);
            }
        });
        deck.addView(seek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));
        LinearLayout times = new LinearLayout(this);
        elapsed = label("0:00", 12, MUTED, false);
        elapsed.setFontFeatureSettings("tnum");
        durationLabel = label("0:00", 12, MUTED, false);
        durationLabel.setFontFeatureSettings("tnum");
        times.addView(elapsed, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        times.addView(durationLabel);
        deck.addView(times);

        shuffle = transport(R.drawable.ic_shuffle, "Zufallswiedergabe", false, () -> player.setShuffleModeEnabled(!player.getShuffleModeEnabled()));
        previous = transport(R.drawable.ic_previous, "Vorheriger Song", false, () -> player.seekToPreviousMediaItem());
        play = transport(R.drawable.ic_play, "Abspielen", true, this::togglePlayback);
        next = transport(R.drawable.ic_next, "Nächster Song", false, () -> player.seekToNextMediaItem());
        repeat = transport(R.drawable.ic_repeat, "Aktuellen Song in Endlosschleife abspielen", false, () -> player.setRepeatMode(
                player.getRepeatMode() == Player.REPEAT_MODE_ONE ? Player.REPEAT_MODE_OFF : Player.REPEAT_MODE_ONE));
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(0, dp(4), 0, 0);
        for (ImageButton button : new ImageButton[]{shuffle, previous, play, next, repeat}) {
            int size = dp(button == play ? 52 : 48);
            controls.addView(button, wide ? new LinearLayout.LayoutParams(0, size, 1)
                    : new LinearLayout.LayoutParams(size, size));
        }
        deck.addView(controls);

        newest = new SongRow(true);
        newest.setVisibility(View.GONE);
        newest.setOnClickListener(view -> {
            if (catalog != null && catalog.newest != null) playLibrarySong(catalog.newest);
        });
        addWithTopMargin(station, newest, 8);

        libraryDialog = buildLibraryDialog();
        libraryButton = field("Mediathek", () -> libraryDialog.show());
        addWithTopMargin(station, libraryButton, 8);

        homeCatalogStatus = label("", 12, MUTED, false);
        homeCatalogStatus.setGravity(Gravity.CENTER_HORIZONTAL);
        homeCatalogStatus.setVisibility(View.GONE);
        addWithTopMargin(station, homeCatalogStatus, 6);
        return scroll;
    }

    private void applySafeInsets(Window window, View content) {
        if (Build.VERSION.SDK_INT < 30) return;
        window.setDecorFitsSystemWindows(false);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
    }

    private Button soundtrackButton() {
        String title = "Sebas ist schuld.";
        String action = "Soundtrack starten";
        String text = title + "\nWegen ihm mache ich KI-Musik.\n" + action;
        SpannableString copy = new SpannableString(text);
        copy.setSpan(new RelativeSizeSpan(1.4f), 0, title.length(), 0);
        copy.setSpan(new ForegroundColorSpan(ACCENT), 0, title.length(), 0);
        copy.setSpan(new StyleSpan(Typeface.BOLD), 0, title.length(), 0);
        copy.setSpan(new StyleSpan(Typeface.BOLD), text.length() - action.length(), text.length(), 0);
        Button button = field("", this::playSebiSoundtrack);
        button.setSingleLine(false);
        button.setText(copy);
        button.setTextSize(14);
        button.setPadding(dp(14), dp(8), dp(12), dp(8));
        Drawable icon = getDrawable(R.drawable.ic_play).mutate();
        icon.setTint(ACCENT);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, icon, null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape(0xff1E1A16, 14, ACCENT_DIM), null));
        return button;
    }

    private Dialog buildLibraryDialog() {
        Dialog dialog = new Dialog(this, R.style.Theme_Schwafelpatie);
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(BACKGROUND);
        screen.setFocusableInTouchMode(true);
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(8), dp(16), dp(8));
        header.addView(label("Mediathek", 26, INK, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button close = field("Schließen", dialog::dismiss);
        close.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null);
        header.addView(close);
        screen.addView(header);

        ListView list = new ListView(this);
        list.setDivider(new ColorDrawable(BACKGROUND));
        list.setDividerHeight(dp(4));
        list.setItemsCanFocus(true);
        list.setPadding(dp(14), 0, dp(14), dp(8));
        LinearLayout filters = new LinearLayout(this);
        filters.setOrientation(LinearLayout.VERTICAL);
        filters.setPadding(0, 0, 0, dp(8));
        resultCount = label("", 13, MUTED, true);
        libraryAdapter = new LibraryAdapter();
        albums = field("Alle Alben", this::chooseAlbum);
        filters.addView(albums);
        SearchView search = new SearchView(this);
        search.setIconifiedByDefault(false);
        search.setQueryHint("Titel oder Album suchen");
        search.setMaxWidth(Integer.MAX_VALUE);
        search.setBackground(shape(SURFACE, 10, BORDER));
        search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override public boolean onQueryTextSubmit(String query) {
                search.clearFocus();
                return true;
            }
            @Override public boolean onQueryTextChange(String query) {
                searchQuery = query.trim().toLowerCase(Locale.GERMAN);
                libraryAdapter.filter();
                return true;
            }
        });
        LinearLayout.LayoutParams searchSize = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchSize.setMargins(dp(14), 0, dp(14), dp(8));
        screen.addView(search, searchSize);
        screen.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        miniPlayer = buildMiniPlayer(dialog);
        screen.addView(miniPlayer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        retry = field("Mediathek aktualisieren", this::loadCatalog);
        retry.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null);
        catalogStatus = label("", 12, MUTED, false);
        filters.addView(catalogStatus);
        addWithTopMargin(filters, retry, 8);
        addWithTopMargin(filters, resultCount, 10);
        list.addHeaderView(filters, null, false);
        list.setAdapter(libraryAdapter);
        list.setOnItemClickListener((parent, row, position, id) -> {
            if (parent.getItemAtPosition(position) instanceof MediaItem song && player != null) {
                dialog.dismiss();
                playLibrarySong(song);
            }
        });
        dialog.setContentView(screen);
        Window window = dialog.getWindow();
        applySafeInsets(window, screen);
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        screen.requestFocus();
        return dialog;
    }

    private final class LibraryAdapter extends BaseAdapter {
        private List<MediaItem> source = Collections.emptyList();
        private List<MediaItem> results = Collections.emptyList();
        private String currentId;
        private boolean ready;

        void update(List<MediaItem> visible, String current, boolean canPlay) {
            if (source.equals(visible) && Objects.equals(currentId, current) && ready == canPlay) return;
            source = visible;
            currentId = current;
            ready = canPlay;
            filter();
        }

        void filter() {
            results = new ArrayList<>();
            for (MediaItem song : source) {
                String text = song.mediaMetadata.title + " " + song.mediaMetadata.albumTitle;
                if (text.toLowerCase(Locale.GERMAN).contains(searchQuery)) results.add(song);
            }
            resultCount.setText(results.isEmpty() && !searchQuery.isEmpty() ? "Keine passenden Songs"
                    : searchQuery.isEmpty() ? results.size() + (results.size() == 1 ? " Song" : " Songs")
                    : results.size() + " von " + source.size() + " Songs");
            notifyDataSetChanged();
        }

        @Override public int getCount() { return results.size(); }
        @Override public MediaItem getItem(int position) { return results.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return ready; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            SongRow row = recycled instanceof SongRow songRow ? songRow : new SongRow(false);
            MediaItem song = getItem(position);
            row.bind(song, song.mediaId.equals(currentId));
            return row;
        }
    }

    private final class SongRow extends LinearLayout {
        private final boolean featured;
        private final ImageView art;
        private final TextView name, release;
        private final ImageView indicator;

        SongRow(boolean featured) {
            super(PlayerActivity.this);
            this.featured = featured;
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(10), dp(8), dp(10), dp(8));
            art = new ImageView(PlayerActivity.this);
            art.setImageResource(R.drawable.ic_auto_cover);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.setBackground(shape(RAISED, 7, BORDER));
            art.setClipToOutline(true);
            int side = dp(featured ? 48 : 40);
            LinearLayout.LayoutParams artSize = new LinearLayout.LayoutParams(side, side);
            artSize.setMarginEnd(dp(10));
            addView(art, artSize);
            LinearLayout copy = new LinearLayout(PlayerActivity.this);
            copy.setOrientation(VERTICAL);
            if (featured) {
                TextView badge = label("NEU IN DER MEDIATHEK", 10, SIGNAL, true);
                badge.setLetterSpacing(.08f);
                copy.addView(badge);
            }
            name = label("", featured ? 16 : 15, INK, true);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            copy.addView(name);
            release = label("", 12, MUTED, false);
            release.setSingleLine(true);
            release.setEllipsize(TextUtils.TruncateAt.END);
            copy.addView(release);
            addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            indicator = new ImageView(PlayerActivity.this);
            indicator.setImageResource(R.drawable.ic_play);
            indicator.setScaleType(ImageView.ScaleType.CENTER);
            LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(dp(34), dp(34));
            iconSize.setMarginStart(dp(6));
            addView(indicator, iconSize);
        }

        void bind(MediaItem song, boolean current) {
            showArtwork(art, song.mediaMetadata.artworkUri);
            name.setText(song.mediaMetadata.title);
            name.setTextColor(current ? ACCENT : INK);
            release.setText(song.mediaMetadata.albumTitle);
            setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE),
                    shape(featured ? RAISED : current ? 0xff1D2433 : SURFACE, featured ? 14 : 10,
                            current ? ACCENT : featured ? ACCENT_DIM : BORDER), null));
            indicator.setBackground(featured ? shape(ACCENT, 17, Color.TRANSPARENT) : null);
            indicator.setImageTintList(ColorStateList.valueOf(featured ? BACKGROUND : current ? ACCENT : MUTED));
            setContentDescription((featured ? "Neu in der Mediathek. " : "") + song.mediaMetadata.title
                    + ". " + song.mediaMetadata.albumTitle + (current ? ". Aktueller Titel" : ""));
        }
    }

    private String shareUrl(MediaItem song) {
        return Uri.parse(Catalog.SITE.toString())
                .buildUpon()
                .appendQueryParameter("song", song.mediaId)
                .build()
                .toString();
    }

    private void shareCurrentSong() {
        if (displayedSong == null) return;
        String url = shareUrl(displayedSong);
        String title = displayedSong.mediaMetadata.title == null
                ? "Schwafelpatie FM" : displayedSong.mediaMetadata.title.toString();
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, title + " – Schwafelpatie FM");
        intent.putExtra(Intent.EXTRA_TEXT, url);
        Intent chooser = Intent.createChooser(intent, "Song teilen");
        chooser.putExtra(Intent.EXTRA_TITLE, title);
        try {
            startActivity(chooser);
        } catch (ActivityNotFoundException ignored) {
            copyCurrentSongLink();
        }
    }

    private boolean copyCurrentSongLink() {
        if (displayedSong == null) return false;
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) return false;
        clipboard.setPrimaryClip(ClipData.newPlainText("Schwafelpatie FM", shareUrl(displayedSong)));
        Toast.makeText(this, "Link kopiert!", Toast.LENGTH_SHORT).show();
        return true;
    }

    private void seekTo(int value) {
        if (player != null && player.isCurrentMediaItemSeekable() && player.getDuration() > 0) {
            player.seekTo(player.getDuration() * value / SEEK_STEPS);
        }
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    private Button field(String title, Runnable action) {
        Button view = new Button(this);
        view.setAllCaps(false);
        view.setText(title);
        view.setTextColor(controlColors(INK));
        view.setTextSize(15);
        view.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setPadding(dp(12), 0, dp(10), 0);
        view.setMinHeight(dp(46));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape(SURFACE, 8, BORDER), null));
        Drawable arrow = getDrawable(R.drawable.ic_chevron).mutate();
        arrow.setTint(MUTED);
        view.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, arrow, null);
        view.setCompoundDrawablePadding(dp(6));
        view.setOnClickListener(ignored -> action.run());
        return view;
    }

    private ImageButton transport(int icon, String description, boolean primary, Runnable action) {
        ImageButton view = new ImageButton(this);
        view.setContentDescription(description);
        view.setPadding(0, 0, 0, 0);
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setImageResource(icon);
        view.setImageTintList(controlColors(primary ? BACKGROUND : INK));
        StateListDrawable fill = new StateListDrawable();
        fill.addState(new int[]{android.R.attr.state_selected}, shape(ACCENT, 28, Color.TRANSPARENT));
        fill.addState(new int[0], shape(primary ? ACCENT : Color.TRANSPARENT, 28, Color.TRANSPARENT));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x50F5A623), fill, shape(Color.WHITE, 28, Color.TRANSPARENT)));
        view.setOnClickListener(ignored -> action.run());
        return view;
    }

    private View buildMiniPlayer(Dialog dialog) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(8), dp(10), dp(8));
        bar.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape(SURFACE, 0, BORDER), null));
        bar.setOnClickListener(ignored -> dialog.dismiss());

        miniCover = new ImageView(this);
        miniCover.setImageResource(R.drawable.ic_auto_cover);
        miniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        miniCover.setBackground(shape(RAISED, 7, BORDER));
        miniCover.setClipToOutline(true);
        LinearLayout.LayoutParams artSize = new LinearLayout.LayoutParams(dp(42), dp(42));
        artSize.setMarginEnd(dp(10));
        bar.addView(miniCover, artSize);

        LinearLayout copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        miniTrack = label(Catalog.STATION_NAME, 14, INK, true);
        miniTrack.setSingleLine(true);
        miniTrack.setEllipsize(TextUtils.TruncateAt.END);
        miniAlbum = label("", 12, MUTED, false);
        miniAlbum.setSingleLine(true);
        miniAlbum.setEllipsize(TextUtils.TruncateAt.END);
        copy.addView(miniTrack);
        copy.addView(miniAlbum);
        bar.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        miniPlay = transport(R.drawable.ic_play, "Abspielen", true, this::togglePlayback);
        LinearLayout.LayoutParams playSize = new LinearLayout.LayoutParams(dp(42), dp(42));
        playSize.setMarginStart(dp(8));
        bar.addView(miniPlay, playSize);
        return bar;
    }

    private ColorStateList controlColors(int normal) {
        return new ColorStateList(new int[][]{
                new int[]{-android.R.attr.state_enabled},
                new int[]{android.R.attr.state_selected},
                new int[0]
        }, new int[]{DISABLED, BACKGROUND, normal});
    }

    private void addWithTopMargin(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        size.topMargin = dp(margin);
        parent.addView(child, size);
    }


    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
