package dev.minios.ocremote.chat;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Binder fixture in the test APK's separate process. Keep it independent of the target's Kotlin runtime. */
public final class HeldChatAttachmentProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.minios.ocremote.androidtest.held-chat-attachment";
    private static final String FILENAME = "held-attachment.txt";
    private static final long READ_TIMEOUT_SECONDS = 30;

    private static final class Document {
        final File file;
        final AtomicBoolean opened = new AtomicBoolean();
        final CountDownLatch release = new CountDownLatch(1);

        Document(File file) {
            this.file = file;
        }
    }

    private final ConcurrentHashMap<String, Document> documents = new ConcurrentHashMap<>();

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        String id = Objects.requireNonNull(arg, "Missing held document ID");
        Bundle result = new Bundle();
        if ("create".equals(method)) {
            create(id);
            return result;
        }
        if ("remove".equals(method)) {
            Document removed = documents.remove(id);
            if (removed != null) {
                removed.release.countDown();
                if (!removed.file.delete() && removed.file.exists()) {
                    throw new IllegalStateException("Could not remove held chat document");
                }
            }
            return result;
        }
        Document document = documents.get(id);
        if (document == null) throw new IllegalArgumentException("Unknown held document");
        switch (method) {
            case "isOpenRequested":
                result.putBoolean("opened", document.opened.get());
                break;
            case "release":
                document.release.countDown();
                break;
            default:
                throw new IllegalArgumentException("Unknown held document action: " + method);
        }
        return result;
    }

    private void create(String id) {
        File file = null;
        boolean installed = false;
        try {
            file = File.createTempFile("held-chat-", ".txt", Objects.requireNonNull(getContext()).getCacheDir());
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write("Held chat attachment".getBytes(StandardCharsets.UTF_8));
            }
            if (documents.putIfAbsent(id, new Document(file)) != null) {
                throw new IllegalArgumentException("Duplicate held document ID");
            }
            installed = true;
        } catch (IOException e) {
            throw new IllegalStateException("Could not create held chat document", e);
        } finally {
            if (!installed && file != null) file.delete();
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Held chat document is read-only");
        Document document = document(uri);
        document.opened.set(true);
        try {
            if (!document.release.await(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new FileNotFoundException("Held chat read was not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FileNotFoundException("Held chat read was interrupted");
        }
        return ParcelFileDescriptor.open(document.file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        final Document document;
        try {
            document = document(uri);
        } catch (FileNotFoundException ignored) {
            return null;
        }
        MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[]{FILENAME, document.file.length()});
        return cursor;
    }

    private Document document(Uri uri) throws FileNotFoundException {
        String id = uri.getLastPathSegment();
        Document document = id != null ? documents.get(id) : null;
        if (document == null) throw new FileNotFoundException("Unknown held chat document");
        return document;
    }

    @Override public String getType(Uri uri) { return "text/plain"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
