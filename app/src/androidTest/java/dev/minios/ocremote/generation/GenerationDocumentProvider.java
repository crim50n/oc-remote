package dev.minios.ocremote.generation;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Test-APK-only Binder provider: real temporary files/FDs, no static state shared with the test. */
public final class GenerationDocumentProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.minios.ocremote.androidtest.generation-document";
    private final Map<String, Document> documents = new HashMap<>();

    private static final class Document {
        final File file;
        int writes;
        int reads;

        Document(File file) {
            this.file = file;
        }
    }

    @Override public boolean onCreate() { return true; }

    private Document document(String token) {
        Document result = documents.get(token);
        if (result == null) throw new IllegalArgumentException("Unknown generation document: " + token);
        return result;
    }

    @Override
    public synchronized Bundle call(String method, String token, Bundle extras) {
        Bundle result = new Bundle();
        if ("create".equals(method)) {
            if (documents.containsKey(token)) throw new IllegalArgumentException("Duplicate document");
            try {
                File file = File.createTempFile("generation-document-", ".tmp", getContext().getCacheDir());
                try {
                    byte[] seed = extras == null ? null : extras.getByteArray("seed");
                    if (seed != null) {
                        try (FileOutputStream output = new FileOutputStream(file)) {
                            output.write(seed);
                        }
                    }
                    documents.put(token, new Document(file));
                } catch (IOException e) {
                    file.delete();
                    throw e;
                }
            } catch (IOException e) {
                throw new IllegalStateException("Cannot create generation document", e);
            }
            return result;
        }
        Document document = document(token);
        switch (method) {
            case "stats":
                result.putInt("writes", document.writes);
                result.putInt("reads", document.reads);
                result.putBoolean("exists", document.file.isFile());
                result.putLong("bytes", document.file.length());
                break;
            case "remove":
                if (document.file.exists() && !document.file.delete()) {
                    throw new IllegalStateException("Cannot remove generation document");
                }
                documents.remove(token);
                break;
            default:
                throw new IllegalArgumentException("Unknown document control: " + method);
        }
        return result;
    }

    @Override
    public synchronized ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Document document = document(uri.getLastPathSegment());
        if ("r".equals(mode)) {
            document.reads++;
            return ParcelFileDescriptor.open(document.file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if ("wt".equals(mode)) {
            document.writes++;
            return ParcelFileDescriptor.open(document.file, ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
        }
        throw new FileNotFoundException("Unexpected generation document mode: " + mode);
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
