package com.kitsunescan.feature.importing;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/**
 * Runs in the test APK's process, where the target APK's Kotlin runtime is unavailable.
 */
public final class ShareFixtureProvider extends ContentProvider {
    public static final Uri ROOT = Uri.parse("content://com.kitsunescan.test.external-fixtures");
    private static final String TARGET = "com.kitsunescan";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!TARGET.equals(getCallingPackage())) throw new SecurityException("Unexpected fixture caller");
        switch (method) {
            case "publish":
                return publish(Objects.requireNonNull(extras));
            case "revoke":
                Uri uri = Uri.parse(Objects.requireNonNull(arg));
                Objects.requireNonNull(getContext()).revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                file(uri).delete();
                return null;
            default:
                return super.call(method, arg, extras);
        }
    }

    private Bundle publish(Bundle payload) {
        String extension = "application/pdf".equals(payload.getString("mime")) ? "pdf" : "png";
        Uri uri = ROOT.buildUpon().appendPath(UUID.randomUUID() + "." + extension).build();
        try (FileOutputStream output = new FileOutputStream(file(uri))) {
            output.write(Objects.requireNonNull(payload.getByteArray("bytes")));
        } catch (IOException failure) {
            throw new IllegalStateException("Could not create fixture", failure);
        }
        if (payload.getBoolean("grant", true)) {
            Objects.requireNonNull(getContext()).grantUriPermission(TARGET, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        Bundle result = new Bundle();
        result.putParcelable("uri", uri);
        return result;
    }

    private File file(Uri uri) {
        String name = Objects.requireNonNull(uri.getLastPathSegment());
        if (!name.matches("[0-9a-f-]{36}\\.(png|pdf)")) throw new IllegalArgumentException("Invalid fixture name");
        return new File(Objects.requireNonNull(getContext()).getCacheDir(), name);
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new IllegalArgumentException("Read-only fixture");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return Objects.requireNonNull(uri.getLastPathSegment()).endsWith(".pdf") ? "application/pdf" : "image/png";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
