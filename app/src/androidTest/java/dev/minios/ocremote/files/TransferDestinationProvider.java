package dev.minios.ocremote.files;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only DocumentsContract-facing provider. A failed write open can still permit deleteDocument. */
public final class TransferDestinationProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.minios.ocremote.androidtest.transfer-destination";
    private final Map<String, Document> documents = new HashMap<>();
    private static final class Document {
        final File file;
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger deletes = new AtomicInteger();
        boolean denyOpen, nullOpen, brokenPipe, denyCleanup;
        volatile boolean denyRead;
        Document(File file) { this.file = file; }
    }
    @Override public boolean onCreate() { return true; }
    private synchronized Document document(String token) {
        Document value = documents.get(token);
        if (value == null) throw new IllegalArgumentException("Unknown destination fixture");
        return value;
    }
    @Override public Bundle call(String method, String token, Bundle extras) {
        if ("android:deleteDocument".equals(method)) {
            Uri uri = extras.getParcelable("uri");
            deleteOwned(document(uri.getLastPathSegment()));
            return new Bundle();
        }
        Bundle result = new Bundle();
        if ("create".equals(method)) {
            try {
                Document value = new Document(File.createTempFile("destination-", ".bin", getContext().getCacheDir()));
                byte[] seed = extras.getByteArray("seed");
                if (seed != null) try (FileOutputStream out = new FileOutputStream(value.file)) { out.write(seed); }
                value.denyOpen = extras.getBoolean("denyOpen");
                value.nullOpen = extras.getBoolean("nullOpen");
                value.brokenPipe = extras.getBoolean("brokenPipe");
                value.denyCleanup = extras.getBoolean("denyCleanup");
                synchronized (this) {
                    if (documents.containsKey(token)) throw new IllegalArgumentException("Duplicate fixture token");
                    documents.put(token, value);
                }
                getContext().grantUriPermission(extras.getString("package"),
                        DocumentsContract.buildDocumentUri(AUTHORITY, token),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (IOException e) { throw new IllegalStateException(e); }
            return result;
        }
        Document value = document(token);
        if ("stats".equals(method)) {
            result.putInt("writes", value.writes.get()); result.putInt("deletes", value.deletes.get());
            result.putBoolean("exists", value.file.isFile()); result.putLong("bytes", value.file.length());
        } else if ("setReadAccess".equals(method)) {
            // Simulate a provider/permission denial without deleting or rewriting the document.
            value.denyRead = !extras.getBoolean("allowed");
        } else if ("remove".equals(method)) {
            synchronized (this) { documents.remove(token); }
            getContext().revokeUriPermission(DocumentsContract.buildDocumentUri(AUTHORITY, token),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (value.file.exists() && !value.file.delete()) throw new IllegalStateException("Cannot remove fixture file");
        } else throw new IllegalArgumentException("Unknown fixture action");
        return result;
    }
    private void deleteOwned(Document value) {
        value.deletes.incrementAndGet();
        if (value.denyCleanup) throw new UnsupportedOperationException("Fixture refuses cleanup");
        if (value.file.exists() && !value.file.delete()) throw new IllegalStateException("Cannot delete fixture file");
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Document value = document(uri.getLastPathSegment());
        if ("r".equals(mode)) {
            if (value.denyRead) throw new SecurityException("Fixture read permission revoked");
            return ParcelFileDescriptor.open(value.file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if (!"wt".equals(mode)) throw new FileNotFoundException("Unexpected fixture mode");
        int attempt = value.writes.incrementAndGet();
        if (value.denyOpen || (value.denyCleanup && attempt > 1)) throw new FileNotFoundException("Fixture refuses write open");
        if (value.nullOpen) return null;
        if (value.brokenPipe) try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            pipe[0].close(); return pipe[1];
        } catch (IOException e) { throw new FileNotFoundException("Cannot create fixture pipe"); }
        return ParcelFileDescriptor.open(value.file, ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE);
    }
    @Override public int delete(Uri uri, String selection, String[] args) { deleteOwned(document(uri.getLastPathSegment())); return 1; }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
