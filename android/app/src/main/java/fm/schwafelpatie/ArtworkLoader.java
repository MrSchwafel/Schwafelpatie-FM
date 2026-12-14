package fm.schwafelpatie;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;

import androidx.media3.common.MediaMetadata;
import androidx.media3.common.util.BitmapLoader;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSourceBitmapLoader;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.session.CacheBitmapLoader;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;

import java.util.List;

@UnstableApi
final class ArtworkLoader implements BitmapLoader {
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 6_000;
    private static final int MAX_REMOTE_DIMENSION = 768;
    private static final int FALLBACK_DIMENSION = 512;

    private final Context context;
    private final BitmapLoader delegate;
    private volatile Bitmap fallbackBitmap;

    ArtworkLoader(Context context) {
        this.context = context.getApplicationContext();
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(READ_TIMEOUT_MS)
                .setAllowCrossProtocolRedirects(true);
        DefaultDataSource.Factory dataSourceFactory =
                new DefaultDataSource.Factory(this.context, httpFactory);
        DataSourceBitmapLoader remoteLoader = new DataSourceBitmapLoader.Builder(this.context)
                .setDataSourceFactory(dataSourceFactory)
                .setMaximumOutputDimension(MAX_REMOTE_DIMENSION)
                .build();
        this.delegate = new CacheBitmapLoader(remoteLoader);
    }

    static Uri resourceUri(Context context, int drawableRes) {
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(context.getPackageName())
                .appendPath(String.valueOf(drawableRes))
                .build();
    }

    static Uri fallbackUri(Context context) {
        return resourceUri(context, R.drawable.ic_auto_cover);
    }

    static boolean isLocalResource(Uri uri) {
        return uri != null && ContentResolver.SCHEME_ANDROID_RESOURCE.equals(uri.getScheme());
    }

    @Override
    public boolean supportsMimeType(String mimeType) {
        return delegate.supportsMimeType(mimeType);
    }

    @Override
    public ListenableFuture<Bitmap> decodeBitmap(byte[] data) {
        if (data == null || data.length == 0) {
            return Futures.immediateFuture(getFallbackBitmap());
        }
        return Futures.catching(
                delegate.decodeBitmap(data),
                Exception.class,
                ignored -> getFallbackBitmap(),
                MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<Bitmap> loadBitmap(Uri uri) {
        if (uri == null) {
            return Futures.immediateFuture(getFallbackBitmap());
        }
        if (isLocalResource(uri)) {
            return Futures.immediateFuture(loadResourceBitmap(uri));
        }
        return Futures.catching(
                delegate.loadBitmap(uri),
                Exception.class,
                ignored -> getFallbackBitmap(),
                MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<Bitmap> loadBitmapFromMetadata(MediaMetadata metadata) {
        if (metadata != null) {
            if (metadata.artworkData != null && metadata.artworkData.length > 0) {
                return decodeBitmap(metadata.artworkData);
            }
            if (metadata.artworkUri != null) {
                return loadBitmap(metadata.artworkUri);
            }
        }
        return Futures.immediateFuture(getFallbackBitmap());
    }

    private Bitmap loadResourceBitmap(Uri uri) {
        int resId = parseDrawableResId(uri);
        if (resId == 0 || resId == R.drawable.ic_auto_cover) {
            return getFallbackBitmap();
        }
        Bitmap rendered = renderDrawable(resId, FALLBACK_DIMENSION);
        return rendered != null ? rendered : getFallbackBitmap();
    }

    private int parseDrawableResId(Uri uri) {
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.isEmpty()) return 0;
        try {
            return Integer.parseInt(segments.get(segments.size() - 1));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private Bitmap getFallbackBitmap() {
        Bitmap cached = fallbackBitmap;
        if (cached != null) return cached;
        synchronized (this) {
            if (fallbackBitmap == null) {
                Bitmap rendered = renderDrawable(R.drawable.ic_auto_cover, FALLBACK_DIMENSION);
                fallbackBitmap = rendered != null
                        ? rendered
                        : Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }
            return fallbackBitmap;
        }
    }

    private Bitmap renderDrawable(int drawableRes, int sizePx) {
        Drawable drawable = context.getDrawable(drawableRes);
        if (drawable == null) return null;
        Bitmap bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        drawable.setBounds(0, 0, sizePx, sizePx);
        drawable.draw(canvas);
        return bitmap;
    }
}
