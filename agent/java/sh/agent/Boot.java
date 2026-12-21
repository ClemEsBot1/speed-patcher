package sh.agent;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/** Declared as a provider in the patched manifest: runs before Application.onCreate. */
public final class Boot extends ContentProvider {
    @Override public boolean onCreate() {
        try {
            Native.init();
            Overlay.install((Application) getContext().getApplicationContext());
        } catch (Throwable t) { /* never take the game down */ }
        return true;
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
