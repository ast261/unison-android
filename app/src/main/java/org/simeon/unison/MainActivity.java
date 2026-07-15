package org.simeon.unison;

import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.documentfile.provider.DocumentFile;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    // The unison/ssh/dropbearconvert executables ship as native libs (jniLibs/arm64-v8a/
    // lib*.so) and are extracted to nativeLibraryDir, which — unlike filesDir — is allowed to
    // be exec'd on Android 10+ (W^X). We symlink them into filesDir under their expected names
    // so the rest of the app can keep invoking "./unison", "./dropbearconvert", and let unison
    // find "ssh" via PATH=filesDir. Recreated each launch since nativeLibraryDir can change
    // across app updates.
    private void linkBinary(String libName, String linkName) {
        File link = new File(getFilesDir(), linkName);
        link.delete();
        try {
            Os.symlink(getApplicationInfo().nativeLibraryDir + "/" + libName,
                    link.getAbsolutePath());
        }
        catch (ErrnoException e) {
            Log.e("Unison", "Could not link " + linkName + ": " + e.getMessage());
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        /*
        if (isServiceRunning(false)) {
            startActivity(new Intent(this, ServiceOutputActivity.class));
            this.finish();
            return;
        }*/
        if (Util.isServiceRunning(this, UnisonService.class)) {
            startActivity(new Intent(this, ControlActivity.class));
            this.finish();
            return;
        }

        setContentView(R.layout.settings_activity);
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.settings, new SettingsFragment())
                .commit();

        linkBinary("libunison.so", "unison");
        linkBinary("libssh.so", "ssh");
        linkBinary("libdropbearconvert.so", "dropbearconvert");

        for (String dir : new String[]{"/.unison", "/.ssh"}) {
            File f = new File(getFilesDir(), dir);
            if (!f.exists()) {
                f.mkdir();
            }
        }
    }

    public static class SettingsFragment extends PreferenceFragmentCompat {

        // Scoped storage (Android 10+) forbids reading arbitrary /sdcard paths, so the profile
        // and key are chosen through the Storage Access Framework. The picked URIs are read via
        // ContentResolver — no storage permission needed — and remembered so we can re-import on
        // later launches. The profile picker selects the .unison *folder* (not a single file) so
        // profiles pulled in via "include" directives are copied along with default.prf.
        private final ActivityResultLauncher<Uri> pickConfig =
                registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
                    if (uri != null) importConfig(uri, true);
                });
        private final ActivityResultLauncher<String[]> pickKey =
                registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                    if (uri != null) importKey(uri, true);
                });

        // Sync roots on shared storage (e.g. /storage/emulated/0/...) aren't media files, so
        // scoped storage only exposes them with All-files access (MANAGE_EXTERNAL_STORAGE), which
        // is granted via a dedicated Settings screen rather than a runtime dialog.
        private final ActivityResultLauncher<Intent> grantAllFiles =
                registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r -> {
                    if (hasAllFilesAccess()) {
                        Toast.makeText(getContext(), "All-files access granted", Toast.LENGTH_SHORT).show();
                    }
                });

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey);

            // Refresh the copies in filesDir from the previously picked documents so edits to
            // the source files are picked up. Failures here keep the last good copy in place.
            String configUri = prefs().getString("config_uri", null);
            if (configUri != null) {
                Uri uri = Uri.parse(configUri);
                boolean isTree = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
                        || DocumentsContract.isTreeUri(uri);
                if (isTree) {
                    importConfig(uri, false);
                }
                else {
                    // Stale single-file URI from an older build (profile was a file, not a
                    // folder); drop it so the user re-picks a folder instead of crashing.
                    prefs().edit().remove("config_uri").remove("config_name").apply();
                }
            }
            String keyUri = prefs().getString("key_uri", null);
            if (keyUri != null) importKey(Uri.parse(keyUri), false);

            updateSummaries();
            setRunEnabled(defaultPrf().exists());
        }

        @Override
        public boolean onPreferenceTreeClick(Preference preference) {
            switch (preference.getKey()) {
                case "config_file":
                    pickConfig.launch(null);
                    break;
                case "key_file":
                    pickKey.launch(new String[]{"*/*"});
                    break;
                case "run_once":
                    if (!ensureAllFilesAccess()) break;
                    startActivity(new Intent(getActivity(), ServiceOutputActivity.class).
                            putExtra("background", false));
                    getActivity().finish();
                    break;
                case "run_background":
                    if (!ensureAllFilesAccess()) break;
                    getActivity().startService(new Intent(getActivity(), UnisonService.class));
                    getActivity().finish();
                    break;
                case "log":
                    startActivity(new Intent(getActivity(), FileViewActivity.class).
                            putExtra("file", getActivity().getFilesDir() + "/unison.log"));
                    break;
                case "feedback":
                    startActivity(Intent.createChooser(
                            new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + getString(R.string.email))),
                            "E-mail developer"));
                    break;
                case "about":
                    startActivity(Intent.createChooser(
                            new Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.website))),
                            "Open GitHub page"));
                    break;
            }

            return true;
        }

        private SharedPreferences prefs() {
            return getPreferenceManager().getSharedPreferences();
        }

        private File defaultPrf() {
            return new File(requireContext().getFilesDir(), ".unison/default.prf");
        }

        // Whether unison can read/write arbitrary shared-storage roots. Below Android 11 there is
        // no MANAGE_EXTERNAL_STORAGE; legacy storage behaviour applies, so treat it as available.
        private boolean hasAllFilesAccess() {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                    || Environment.isExternalStorageManager();
        }

        // Returns true if a sync may start now; otherwise sends the user to grant All-files access
        // and returns false so the caller aborts.
        private boolean ensureAllFilesAccess() {
            if (hasAllFilesAccess()) return true;
            Toast.makeText(getContext(),
                    "Grant All-files access so unison can reach your sync folder",
                    Toast.LENGTH_LONG).show();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + requireContext().getPackageName()));
                try {
                    grantAllFiles.launch(intent);
                }
                catch (Exception e) {
                    // Some devices only offer the global list, not the per-app screen.
                    grantAllFiles.launch(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                }
            }
            return false;
        }

        void setRunEnabled(boolean enabled) {
            findPreference("run_once").setEnabled(enabled);
            findPreference("run_background").setEnabled(enabled);
            findPreference("start_boot").setEnabled(enabled);
        }

        // Copies every *.prf from the picked folder into .unison/ (preserving names), so a
        // default.prf that pulls in others via "include" gets those too. If the folder can't be
        // read (grant lost on a launch-time refresh) or holds no profiles, the previous copies
        // are left in place. Run buttons enable only once .unison/default.prf is present.
        private void importConfig(Uri treeUri, boolean persist) {
            if (persist) persistTree(treeUri);

            File unisonDir = new File(requireContext().getFilesDir(), ".unison");

            List<DocumentFile> files = new ArrayList<>();
            try {
                DocumentFile tree = DocumentFile.fromTreeUri(requireContext(), treeUri);
                if (tree != null && tree.isDirectory()) {
                    for (DocumentFile child : tree.listFiles()) {
                        if (child.isFile() && child.getName() != null) {
                            files.add(child);
                        }
                    }
                }
            }
            catch (Exception e) {
                Log.e("Unison", "Could not read profile folder " + treeUri + ": " + e.getMessage());
            }

            if (files.isEmpty()) {
                Log.w("Unison", "No files found under " + treeUri);
            }
            else {
                // Copy every file in the folder (not just *.prf): unison's "include <name>" reads
                // a file named exactly <name>, so extension-less includes like "common" must come
                // along too. Remove only the files a previous pick imported — tracked in
                // config_files — so unison's own runtime state (archives, unison.log) is untouched.
                for (String prev : prefs().getStringSet("config_files", Collections.emptySet())) {
                    new File(unisonDir, prev).delete();
                }
                Set<String> imported = new HashSet<>();
                for (DocumentFile f : files) {
                    try {
                        copy(f.getUri(), new File(unisonDir, f.getName()));
                        imported.add(f.getName());
                    }
                    catch (IOException e) {
                        Log.e("Unison", "Could not copy " + f.getName() + ": " + e.getMessage());
                    }
                }
                prefs().edit().putStringSet("config_files", imported).apply();
            }

            setRunEnabled(defaultPrf().exists());
            updateSummaries();
        }

        // Imports the picked OpenSSH key. dropbearconvert only reads real file paths, so stream
        // the document to a temp file, convert into a scratch file, and swap it over .ssh/dbr_key
        // only on success so a failed re-import can't destroy a working key.
        private void importKey(Uri uri, boolean persist) {
            if (persist) persistPick(uri, "key_uri", "key_name");
            File filesDir = requireContext().getFilesDir();
            File tmpIn = new File(filesDir, ".ssh/openssh_import");
            File tmpOut = new File(filesDir, ".ssh/dbr_key.new");
            File dest = new File(filesDir, ".ssh/dbr_key");
            try {
                copy(uri, tmpIn);
                tmpOut.delete();
                Process proc = Runtime.getRuntime().exec(
                        new String[]{"./dropbearconvert", "openssh", "dropbear",
                                ".ssh/openssh_import", ".ssh/dbr_key.new"},
                        null, filesDir);
                proc.waitFor();
                if (proc.exitValue() == 0 && tmpOut.exists()) {
                    dest.delete();
                    tmpOut.renameTo(dest);
                }
                else {
                    Log.e("Unison", "dropbearconvert failed (exit " + proc.exitValue() + ")");
                    tmpOut.delete();
                }
            }
            catch (Exception e) {
                Log.e("Unison", "Could not import key: " + e.getMessage());
                tmpOut.delete();
            }
            finally {
                tmpIn.delete();
            }
            updateSummaries();
        }

        // Remember a freshly picked folder: take a persistable read grant so it survives reboots,
        // and store the tree URI and folder name for the summary and launch-time refresh.
        private void persistTree(Uri treeUri) {
            try {
                requireContext().getContentResolver().takePersistableUriPermission(
                        treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            catch (SecurityException e) {
                Log.e("Unison", "Could not persist access to " + treeUri + ": " + e.getMessage());
            }
            DocumentFile tree = DocumentFile.fromTreeUri(requireContext(), treeUri);
            String name = (tree != null && tree.getName() != null)
                    ? tree.getName() : treeUri.getLastPathSegment();
            prefs().edit()
                    .putString("config_uri", treeUri.toString())
                    .putString("config_name", name)
                    .apply();
        }

        // Remember a freshly picked document: take a persistable read grant so it survives
        // reboots, and store its URI and display name for summaries and launch-time refresh.
        private void persistPick(Uri uri, String uriKey, String nameKey) {
            try {
                requireContext().getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            catch (SecurityException e) {
                Log.e("Unison", "Could not persist access to " + uri + ": " + e.getMessage());
            }
            prefs().edit()
                    .putString(uriKey, uri.toString())
                    .putString(nameKey, queryName(uri))
                    .apply();
        }

        private void updateSummaries() {
            String configName = prefs().getString("config_name", null);
            String keyName = prefs().getString("key_name", null);
            findPreference("config_file").setSummary(
                    configName != null ? configName : "Tap to choose the folder holding default.prf");
            findPreference("key_file").setSummary(
                    keyName != null ? keyName : "Tap to choose an OpenSSH private key");
        }

        private String queryName(Uri uri) {
            try (Cursor c = requireContext().getContentResolver()
                    .query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (i >= 0) return c.getString(i);
                }
            }
            catch (Exception ignored) {}
            return uri.getLastPathSegment();
        }

        private void copy(Uri src, File dest) throws IOException {
            try (InputStream in = requireContext().getContentResolver().openInputStream(src);
                 OutputStream out = new FileOutputStream(dest)) {
                if (in == null) throw new IOException("Cannot open " + src);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }
}
