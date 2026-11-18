package dev.minios.ocremote.files;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-APK-only source. All data comes from an FD for a file in the target app's cache. */
public final class BlockingUploadSourceProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.minios.ocremote.androidtest.workspace-upload-source";
    private final Map<String, Source> sources = new HashMap<>();

    private static final class Source {
        final ParcelFileDescriptor file;
        final CountDownLatch opened = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger opens = new AtomicInteger();
        final AtomicInteger delivered = new AtomicInteger();

        Source(ParcelFileDescriptor file) {
            this.file = file;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private synchronized Source source(String token) {
        Source result = sources.get(token);
        if (result == null) throw new IllegalArgumentException("Unknown upload source: " + token);
        return result;
    }

    @Override
    public Bundle call(String method, String token, Bundle extras) {
        Bundle result = new Bundle();
        if ("install".equals(method)) {
            ParcelFileDescriptor incoming = extras.getParcelable("file");
            if (incoming == null) throw new IllegalArgumentException("Missing cache-file descriptor");
            try (ParcelFileDescriptor ignored = incoming) {
                synchronized (this) {
                    if (sources.containsKey(token)) throw new IllegalArgumentException("Duplicate token");
                    sources.put(token, new Source(ParcelFileDescriptor.dup(incoming.getFileDescriptor())));
                }
            } catch (IOException e) {
                throw new IllegalStateException("Cannot install cache-file source", e);
            }
            return result;
        }
        Source source = source(token);
        switch (method) {
            case "awaitOpen":
                try {
                    result.putBoolean("opened", source.opened.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for source open", e);
                }
                break;
            case "release":
                source.release.countDown();
                break;
            case "stats":
                result.putInt("opens", source.opens.get());
                result.putInt("delivered", source.delivered.get());
                break;
            case "remove":
                source.release.countDown();
                synchronized (this) {
                    sources.remove(token);
                }
                try {
                    source.file.close();
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot close cache-file source", e);
                }
                break;
            default:
                throw new IllegalArgumentException("Unknown source control: " + method);
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read-only test source");
        Source source = source(uri.getLastPathSegment());
        source.opens.incrementAndGet();
        source.opened.countDown();
        try {
            if (!source.release.await(20, TimeUnit.SECONDS)) {
                throw new FileNotFoundException("Test did not release source open");
            }
            ParcelFileDescriptor descriptor = ParcelFileDescriptor.dup(source.file.getFileDescriptor());
            source.delivered.incrementAndGet();
            return descriptor;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FileNotFoundException("Source open interrupted");
        } catch (IOException e) {
            throw new FileNotFoundException(e.toString());
        }
    }

    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        throw new UnsupportedOperationException();
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
