// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;

/** Runs in the separate test UID. Only fixed, inert data can leave this Activity. */
public final class ShareSourceActivity extends Activity {
    private static final String TYPE = "application/octet-stream";
    private Uri testImage;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String app = getPackageName();
        if (state == null && app.endsWith(".debug.test")) {
            Intent send = new Intent(Intent.ACTION_SEND).setPackage(app.substring(0, app.length() - 5));
            if (getIntent().getBooleanExtra("textOnly", false)) {
                send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, "fixture text");
            } else if (Build.VERSION.SDK_INT >= 35 && getIntent().hasExtra("media")) {
                sendMedia(send, getIntent().getStringExtra("media"));
                return;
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

    // Use a real MediaStore row owned by this UID. A FileProvider cannot
    // reproduce the Android 16 caller permission failure for local photos.
    private void sendMedia(Intent send, String mode) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "NovaScale-fixture.png");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        testImage = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        try (OutputStream out = getContentResolver().openOutputStream(testImage)) {
            Bitmap image = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888);
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException();
        } catch (IOException e) { throw new IllegalStateException(e); }
        Uri stream = "qualified".equals(mode)
                ? testImage.buildUpon().encodedAuthority("0@media").build() : testImage;
        send.setType("image/png").putExtra(Intent.EXTRA_STREAM, stream);
        send.setClipData(ClipData.newRawUri("Fixture", testImage));
        if (!"denied".equals(mode)) send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (Build.VERSION.SDK_INT >= 35 && "identified".equals(mode)) {
            startActivityForResult(send, 1, ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        } else {
            startActivityForResult(send, 1);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (testImage != null) getContentResolver().delete(testImage, null, null);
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
