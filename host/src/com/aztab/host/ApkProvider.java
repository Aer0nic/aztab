package com.aztab.host;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.OpenableColumns;

/** Serves the bundled tablet APK so it can be shared over Bluetooth for the first install. */
public class ApkProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://com.aztab.host.apk/AzTabDisplay.apk");

    @Override public boolean onCreate() { return true; }

    // Bluetooth file transfer (OPP) refuses APKs, and Fire OS 7 also refuses zip. Every receiver accepts images,
    // so we label it one; the file keeps its .apk name on the tablet.
    @Override public String getType(Uri uri) { return "image/jpeg"; }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) {
        try { return getContext().getAssets().openFd("display.apk"); } catch (Exception e) { return null; }
    }

    @Override public Cursor query(Uri uri, String[] proj, String sel, String[] args, String sort) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        long size = 0;
        try (AssetFileDescriptor fd = getContext().getAssets().openFd("display.apk")) { size = fd.getLength(); } catch (Exception ignored) {}
        c.addRow(new Object[]{"AzTabDisplay.apk", size});
        return c;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
