package org.tvagent;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/** Serves exactly one file — the downloaded update APK in the app cache —
 *  to the system package installer via a content:// URI. Android 7+
 *  forbids handing file:// URIs to other apps, and the installer needs
 *  read access; this tiny provider (exported=false, URI grants only)
 *  is the framework-native way without extra dependencies. */
public class UpdateProvider extends ContentProvider {
    public static final String AUTHORITY = "org.tvagent.update";
    public static final String APK_NAME = "update.apk";

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!APK_NAME.equals(uri.getLastPathSegment())) throw new FileNotFoundException("unknown path");
        File f = new File(getContext().getCacheDir(), APK_NAME);
        if (!f.exists()) throw new FileNotFoundException("no update downloaded");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) { return 0; }
}
