package com.limelight;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Exposes the downloaded self-update APK from internal cache to Android's package installer
 * without pulling in AndroidX FileProvider.
 */
public class UpdateApkProvider extends ContentProvider {
    public static final String AUTHORITY = "update." + BuildConfig.APPLICATION_ID;
    public static final String APK_FILENAME = "moonlight-tcl-update.apk";
    private static final String APK_MIME_TYPE = "application/vnd.android.package-archive";
    private static final String EXPECTED_PATH = "/apk/" + APK_FILENAME;

    public static File getUpdateFile(Context context) {
        File dir = new File(context.getCacheDir(), "updates");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, APK_FILENAME);
    }

    public static Uri getApkUri() {
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .appendPath("apk")
                .appendPath(APK_FILENAME)
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new UnsupportedOperationException("UpdateApkProvider is read-only");
        }
        if (!EXPECTED_PATH.equals(uri.getPath())) {
            throw new FileNotFoundException("Unexpected update URI: " + uri);
        }
        File file = getUpdateFile(getContext());
        if (!file.exists()) {
            throw new FileNotFoundException("Update APK missing: " + file);
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        if (!EXPECTED_PATH.equals(uri.getPath())) {
            return null;
        }
        File file = getUpdateFile(getContext());
        String[] cols = projection != null ? projection : new String[] {
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE
        };
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = APK_FILENAME;
            }
            else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.exists() ? file.length() : 0L;
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return EXPECTED_PATH.equals(uri.getPath()) ? APK_MIME_TYPE : null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("UpdateApkProvider is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("UpdateApkProvider is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("UpdateApkProvider is read-only");
    }
}
