package dev.rustify.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Lets the user pick any folder with the system picker, then copies its music into the app's own
 * storage. Rust reads that copy by path, like every other local folder, and the app needs no
 * permission to the folder after the copy.
 *
 * The result goes to shared preferences: {@link #take} returns the copied folder's path, an empty
 * string when nothing was added, or null while the picker is still open.
 */
public final class FolderPickerActivity extends Activity {
    private static final int REQUEST_TREE = 3;
    private static final String PREFS = "rustify_folder_pick";
    private static final String KEY_RESULT = "result";
    private static final String[] AUDIO_EXTENSIONS = {"mp3", "m4a", "aac", "flac", "ogg", "wav"};

    /** Starts the picker. A result from an earlier pick is dropped. */
    public static void launch(Context context) {
        prefs(context).edit().remove(KEY_RESULT).apply();
        context.startActivity(new Intent(context, FolderPickerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** The outcome of the last pick, once; null while the picker is still open. */
    public static String take(Context context) {
        SharedPreferences prefs = prefs(context);
        if (!prefs.contains(KEY_RESULT)) {
            return null;
        }
        String result = prefs.getString(KEY_RESULT, "");
        prefs.edit().remove(KEY_RESULT).apply();
        return result;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            // The system recreated us; the pick is still running or already reported.
            return;
        }
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(pick, REQUEST_TREE);
        } catch (RuntimeException noPicker) {
            // No document picker on this device.
            finishWith("");
        }
    }

    @Override
    protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request != REQUEST_TREE) {
            return;
        }
        Uri tree = data == null ? null : data.getData();
        if (code != RESULT_OK || tree == null) {
            finishWith("");
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // The provider does not keep the grant; the copy below still works while we run.
        }
        final Context app = getApplicationContext();
        final File dest = destinationFor(app, tree);
        new Thread(() -> {
            String result;
            try {
                String rootId = DocumentsContract.getTreeDocumentId(tree);
                copyTree(app, tree, rootId, dest);
                result = dest.getAbsolutePath();
            } catch (RuntimeException | java.io.IOException failed) {
                result = "";
            }
            prefs(app).edit().putString(KEY_RESULT, result).apply();
        }, "rustify-folder-copy").start();
        finish();
    }

    private void finishWith(String result) {
        prefs(this).edit().putString(KEY_RESULT, result).apply();
        finish();
    }

    /** One folder per picked tree; the same folder always lands in the same place. */
    static File destinationFor(Context context, Uri tree) {
        String name = "folder";
        try (Cursor c = context.getContentResolver().query(
                DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                new String[] {DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) {
                name = c.getString(0);
            }
        } catch (RuntimeException ignored) {
            // A name is only for readability; the id keeps folders apart.
        }
        String safe = name.replaceAll("[/\\\\:*?\"<>|]", "_").trim();
        String id = Integer.toHexString(tree.toString().hashCode());
        return new File(new File(context.getFilesDir(), "music-folders"), safe + "-" + id);
    }

    /** Copies the audio files under one document, keeping the folder structure. */
    static void copyTree(Context context, Uri tree, String documentId, File dest) throws java.io.IOException {
        if (!dest.isDirectory() && !dest.mkdirs()) {
            throw new java.io.IOException("cannot create " + dest);
        }
        ContentResolver resolver = context.getContentResolver();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId);
        try (Cursor c = resolver.query(children, new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (c == null) {
                return;
            }
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? -1L : c.getLong(3);
                if (id == null || name == null) {
                    continue;
                }
                String safe = name.replaceAll("[/\\\\:*?\"<>|]", "_");
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    copyTree(context, tree, id, new File(dest, safe));
                } else if (isAudio(safe)) {
                    copyFile(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id),
                            new File(dest, safe), size);
                }
            }
        }
    }

    private static void copyFile(ContentResolver resolver, Uri from, File to, long size) throws java.io.IOException {
        if (size > 0 && to.length() == size) {
            return; // Copied before, and the size still matches.
        }
        File part = new File(to.getParentFile(), to.getName() + ".part");
        try (InputStream in = resolver.openInputStream(from);
             OutputStream out = new FileOutputStream(part)) {
            if (in == null) {
                throw new java.io.IOException("no stream for " + from);
            }
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
        }
        if (!part.renameTo(to)) {
            throw new java.io.IOException("cannot rename " + part);
        }
    }

    static boolean isAudio(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (String known : AUDIO_EXTENSIONS) {
            if (known.equals(ext)) {
                return true;
            }
        }
        return false;
    }
}
