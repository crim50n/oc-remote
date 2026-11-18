package dev.minios.ocremote.files;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Test-only writable Binder provider with a deterministic held-open destination. */
public final class HeldTransferDocumentProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.minios.ocremote.androidtest.held-transfer-document";
    private final Map<String, Document> documents = new HashMap<>();
    private static final class Document {
        final File file;
        final CountDownLatch opened = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Document(File file) { this.file = file; }
    }
    @Override public boolean onCreate() { return true; }
    private synchronized Document document(String token) {
        Document value = documents.get(token);
        if (value == null) throw new IllegalArgumentException("Unknown fixture document");
        return value;
    }
    @Override public Bundle call(String method, String token, Bundle extras) {
        Bundle result = new Bundle();
        if ("create".equals(method)) {
            try {
                synchronized (this) {
                    if (documents.containsKey(token)) throw new IllegalArgumentException("Duplicate fixture document");
                    documents.put(token, new Document(File.createTempFile("held-transfer-", ".bin", getContext().getCacheDir())));
                }
            } catch (IOException e) { throw new IllegalStateException(e); }
            return result;
        }
        Document value = document(token);
        switch (method) {
            case "awaitOpen":
                try { result.putBoolean("opened", value.opened.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                break;
            case "release": value.release.countDown(); break;
            case "stats": result.putLong("bytes", value.file.length()); break;
            case "remove":
                value.release.countDown();
                synchronized (this) { documents.remove(token); }
                if (value.file.exists() && !value.file.delete()) throw new IllegalStateException("Cannot remove fixture document");
                break;
            default: throw new IllegalArgumentException("Unknown fixture action");
        }
        return result;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Document value = document(uri.getLastPathSegment());
        if ("r".equals(mode)) return ParcelFileDescriptor.open(value.file, ParcelFileDescriptor.MODE_READ_ONLY);
        if (!"wt".equals(mode)) throw new FileNotFoundException("Unexpected fixture mode");
        value.opened.countDown();
        try {
            if (!value.release.await(20, TimeUnit.SECONDS)) throw new FileNotFoundException("Fixture open was not released");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new FileNotFoundException("Fixture interrupted"); }
        return ParcelFileDescriptor.open(value.file, ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE);
    }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
