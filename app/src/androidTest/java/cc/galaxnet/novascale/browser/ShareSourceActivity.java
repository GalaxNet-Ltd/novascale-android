// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;

/** Runs in the separate test UID. Only fixed, inert data can leave this Activity. */
public final class ShareSourceActivity extends Activity {
    private static final String TYPE = "application/octet-stream";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String app = getPackageName();
        if (state == null && app.endsWith(".debug.test")) {
            Intent send = new Intent(Intent.ACTION_SEND).setPackage(app.substring(0, app.length() - 5));
            if (getIntent().getBooleanExtra("textOnly", false)) {
                send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, "fixture text");
            } else {
                String path = getIntent().getBooleanExtra("small", false) ? "/small" : "/document";
                if (getIntent().getBooleanExtra("restart", false)) {
                    try { openFileOutput("restart-provider", MODE_PRIVATE).close(); }
                    catch (IOException error) { throw new IllegalStateException(error); }
                    path = "/restart";
                }
                Uri uri = Uri.parse("content://fixture.share." + app + path);
                send.setType(TYPE).putExtra(Intent.EXTRA_STREAM, uri);
                send.setClipData(ClipData.newRawUri("Fixture", uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            startActivity(send);
        }
        finish();
    }

    /** Unknown-length, non-seekable source. The SSH host verifies every received byte. */
    public static final class AttachmentProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return TYPE; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            MatrixCursor cursor = new MatrixCursor(new String[]{ OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE });
            cursor.addRow(new Object[]{ "fixture data.bin", null });
            return cursor;
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            boolean small = "/small".equals(uri.getPath());
            boolean restart = "/restart".equals(uri.getPath());
            if (restart && getContext().deleteFile("restart-provider")) {
                // Fail exactly the first open, in a dedicated test-provider process.
                if (!android.app.Application.getProcessName().endsWith(":sharefixture")) throw new AssertionError();
                android.os.Process.killProcess(android.os.Process.myPid());
                throw new AssertionError();
            }
            if ((!small && !restart && !"/document".equals(uri.getPath())) || !"r".equals(mode)) throw new FileNotFoundException();
            try {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                new Thread(() -> {
                    try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                        byte[] payload = new byte[small ? 256 : 280 * 256];
                        for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
                        out.write(payload);
                    } catch (IOException ignored) { /* Receiver cancelled. */ }
                }).start();
                return pipe[0];
            } catch (IOException error) { throw new FileNotFoundException(); }
        }

        @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String where, String[] args) { return 0; }
    }
}
