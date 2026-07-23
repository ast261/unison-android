package org.simeon.unison;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Base64;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    // POST_NOTIFICATIONS is a runtime permission on Android 13+, and the notification is the only
    // place the sync status (icon + state text) is ever shown. Ungranted, notify() calls are
    // enqueued and silently dropped — the service runs on with no visible sign of it.
    private final ActivityResultLauncher<String> requestNotifications =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (!granted) {
                    Toast.makeText(this, "Without notification access the sync status icon "
                            + "will not be shown", Toast.LENGTH_LONG).show();
                }
            });

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return;
        requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS);
    }

    // The unison/unison-fsmonitor/ssh executables ship as native libs (jniLibs/arm64-v8a/lib*.so)
    // and are extracted to nativeLibraryDir, which — unlike filesDir — is allowed to be exec'd on
    // Android 10+ (W^X). We symlink them into filesDir under their expected names so the rest of
    // the app can keep invoking "./unison", and let unison find "ssh" and "unison-fsmonitor" via
    // PATH=filesDir. Recreated each launch since nativeLibraryDir can change across app updates.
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

        setContentView(R.layout.main_activity);
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.settings, SettingsFragment.create(R.xml.root_preferences))
                .commit();
        getSupportFragmentManager().addOnBackStackChangedListener(this::syncActionBar);

        ensureNotificationPermission();

        linkBinary("libunison.so", "unison");
        linkBinary("libunison-fsmonitor.so", "unison-fsmonitor");
        linkBinary("libssh.so", "ssh");

        for (String dir : new String[]{"/.unison", "/.ssh"}) {
            File f = new File(getFilesDir(), dir);
            if (!f.exists()) {
                f.mkdir();
            }
        }
        // Left behind by installs that used Dropbear: a private key in a format nothing here
        // reads any more. It is still a private key, so don't keep it lying around. The
        // dropbearconvert symlink is dead too — linkBinary no longer creates it, and an existing
        // one points into the APK dir of whichever install predated the switch to OpenSSH.
        new File(getFilesDir(), ".ssh/dbr_key").delete();
        new File(getFilesDir(), "dropbearconvert").delete();
    }

    // Read fresh each time the screen is shown rather than once in onCreate: a sync started from
    // here appends to the log while the activity is stopped, and Configuration is a fragment on
    // top of this same activity, so returning from it comes back through onResume too. A live run
    // owns the view while it is bound, so don't overwrite it with the file.
    @Override
    protected void onResume() {
        super.onResume();
        if (binder == null) loadLog();
    }

    private void loadLog() {
        if (findViewById(R.id.log_text) == null) return;  // routed to ControlActivity; no layout
        String log = readLog();
        showLog(log != null ? log : getString(R.string.log_empty));
    }

    // null when there is no log file yet — the normal state before the first sync, not an error.
    private String readLog() {
        File log = new File(getFilesDir(), "unison.log");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(new FileInputStream(log)))) {
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
        }
        catch (FileNotFoundException e) {
            return null;
        }
        catch (IOException e) {
            Log.e("Unison", "Could not read " + log + ": " + e.getMessage());
        }
        return sb.toString();
    }

    private void showLog(String text) {
        ((TextView) findViewById(R.id.log_text)).setText(text);
        // The tail is the interesting end, and it is what "View log file" used to land on.
        ScrollView scroll = findViewById(R.id.log_scroll);
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private OutputServiceBinder binder;

    private boolean bound;

    // What the log held before the current run started. The service writes each line to unison.log
    // *and* broadcasts it, so the run's own output would appear twice if this were re-read from the
    // file mid-run. Snapshotting before binding avoids that without any racing against the writer.
    private String logPrefix = "";

    // "Start Unison" used to hand off to ServiceOutputActivity and finish this one; the run now
    // streams into the log below the buttons instead.
    //
    // Binding *is* the trigger: SingleRunService starts unison from onBind, not onStartCommand, so
    // BIND_AUTO_CREATE both creates the service and begins the sync. onBind runs once per service
    // instance, so tapping again during a run rebinds without starting a second unison.
    void startSingleRun() {
        if (bound) return;   // a run is already streaming into the log
        String log = readLog();
        logPrefix = log != null ? log : "";
        bound = bindService(new Intent(this, SingleRunService.class), connection,
                Context.BIND_AUTO_CREATE);
    }

    // Let go of the service. Staying bound to a finished run would keep the spent instance alive,
    // and since onBind is what starts unison and only runs once per instance, the next tap would
    // silently do nothing at all.
    private void releaseRun() {
        if (!bound) return;
        if (binder != null) binder.removeListener(outputListener);
        unbindService(connection);
        bound = false;
        binder = null;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releaseRun();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            binder = (OutputServiceBinder) service;
            binder.addListener(outputListener);
            showLog(logPrefix + binder.getBuffer());
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            binder = null;
        }
    };

    private final OutputServiceListener outputListener = new OutputServiceListener() {
        @Override
        public void onOutputUpdate() {
            runOnUiThread(() -> showLog(logPrefix + binder.getBuffer()));
        }

        // SingleRunService broadcasts this once, when the run is over.
        @Override
        public void onStatusChange() {
            runOnUiThread(() -> {
                releaseRun();
                // The file is the fuller record: it carries the "---- unison started ----" header,
                // which openLog writes but never broadcasts.
                loadLog();
            });
        }
    };

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main, menu);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        // The gear is the way *into* Configuration; hide it once we are already there.
        menu.findItem(R.id.action_configure).setVisible(!inConfiguration());
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.action_configure) {
            getSupportFragmentManager()
                    .beginTransaction()
                    .replace(R.id.settings, SettingsFragment.create(R.xml.config_preferences))
                    .addToBackStack(null)
                    .commit();
            return true;
        }
        if (item.getItemId() == android.R.id.home) {
            getSupportFragmentManager().popBackStack();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private boolean inConfiguration() {
        return getSupportFragmentManager().getBackStackEntryCount() > 0;
    }

    // Configuration is a second screen hosted by this same activity, so the action bar has to be
    // driven by hand: app name + gear at the top level, screen title + up arrow inside. The log is
    // hidden there for the same reason — it is a sibling of the fragment container, not inside it,
    // so replacing the fragment would otherwise leave the log sitting under the Configuration
    // rows. With it gone the preference list is the only weighted child and takes the screen.
    private void syncActionBar() {
        ActionBar bar = getSupportActionBar();
        if (bar != null) {
            bar.setDisplayHomeAsUpEnabled(inConfiguration());
            bar.setTitle(inConfiguration()
                    ? getString(R.string.title_configuration) : getString(R.string.app_name));
        }
        invalidateOptionsMenu();

        int logVisibility = inConfiguration() ? View.GONE : View.VISIBLE;
        findViewById(R.id.log_divider).setVisibility(logVisibility);
        findViewById(R.id.log_header).setVisibility(logVisibility);
        findViewById(R.id.log_scroll).setVisibility(logVisibility);
    }

    public static class SettingsFragment extends PreferenceFragmentCompat {

        // Which preference tree this instance shows: the launch screen (root_preferences) or the
        // Configuration screen behind the action-bar gear (config_preferences). One fragment class
        // serves both because the import logic behind config_file/key_file lives here.
        private static final String ARG_PREFS_RES = "prefs_res";

        static SettingsFragment create(int prefsRes) {
            SettingsFragment f = new SettingsFragment();
            Bundle args = new Bundle();
            args.putInt(ARG_PREFS_RES, prefsRes);
            f.setArguments(args);
            return f;
        }

        private int prefsRes() {
            return getArguments() == null
                    ? R.xml.root_preferences : getArguments().getInt(ARG_PREFS_RES);
        }

        // The profile is chosen with a plain java.io.File browser (see browseForProfile), NOT the
        // Storage Access Framework: SAF proved unreliable on some devices — the folder picker
        // (ACTION_OPEN_DOCUMENT_TREE) rejects most /sdcard folders ("choose another folder"), and
        // the single-file picker (ACTION_OPEN_DOCUMENT) showed an empty internal-storage root.
        // Raw access works directly under All-files access (MANAGE_EXTERNAL_STORAGE), which the
        // app already needs to reach shared-storage sync roots. The key still uses SAF (a single
        // file, copied once), which is less prone to the folder issues above.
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

        // A background sync keeps one idle ssh connection open for hours, and Doze kills exactly
        // that: it withholds network from a non-exempt app, Android destroys the sockets, and the
        // run dies with "Software caused connection abort" (see the lock note in UnisonService).
        // The exemption also keeps that service's reconnect Timer firing on schedule rather than
        // whenever the device next happens to wake — the log showed 18- to 150-minute gaps against
        // a 10 s retry interval. Advisory, not required: the sync starts whatever the user answers,
        // so unlike grantAllFiles the callback runs it rather than just reporting.
        private final ActivityResultLauncher<Intent> requestUnrestrictedBattery =
                registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                        r -> startBackgroundSync());

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(prefsRes(), rootKey);

            // Re-import the profile and key from the previously chosen sources on every launch so
            // edits to them are picked up. Failures here (e.g. the profile file moved, or All-files
            // access not granted yet) keep the last good copy in place. Only the launch screen does
            // this, so opening Configuration doesn't re-import both files on every visit.
            if (prefsRes() != R.xml.root_preferences) return;

            String configPath = prefs().getString("config_path", null);
            if (configPath != null) {
                File src = new File(configPath);
                if (src.isFile()) importConfig(src);
            }
            String keyUri = prefs().getString("key_uri", null);
            if (keyUri != null) importKey(Uri.parse(keyUri), false);
        }

        // Not onCreatePreferences: the launch screen is only *stopped* while Configuration is on
        // top of it, so a profile imported there would otherwise leave its run buttons disabled
        // until the next launch.
        @Override
        public void onResume() {
            super.onResume();
            updateSummaries();
            setRunEnabled(defaultPrf().exists());
        }

        @Override
        public boolean onPreferenceTreeClick(Preference preference) {
            switch (preference.getKey()) {
                case "config_file":
                    if (!ensureAllFilesAccess()) break;
                    File start = Environment.getExternalStorageDirectory();
                    String prev = prefs().getString("config_path", null);
                    if (prev != null) {
                        File parent = new File(prev).getParentFile();
                        if (parent != null && parent.isDirectory()) start = parent;
                    }
                    browseForProfile(start);
                    break;
                case "key_file":
                    pickKey.launch(new String[]{"*/*"});
                    break;
                case "run_once":
                    if (!ensureAllFilesAccess()) break;
                    ((MainActivity) requireActivity()).startSingleRun();
                    break;
                case "run_background":
                    if (!ensureAllFilesAccess()) break;
                    if (ensureUnrestrictedBattery()) startBackgroundSync();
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

        // True if the background sync may start right now. False means the Doze-exemption dialog
        // has been launched instead and its result callback will start it — the answer doesn't
        // matter, so there is no path here that refuses to sync.
        private boolean ensureUnrestrictedBattery() {
            PowerManager power =
                    (PowerManager) requireContext().getSystemService(Context.POWER_SERVICE);
            String pkg = requireContext().getPackageName();
            if (power.isIgnoringBatteryOptimizations(pkg)) return true;
            Toast.makeText(getContext(),
                    "Allow unrestricted battery use, or the sync will stop whenever the phone sleeps",
                    Toast.LENGTH_LONG).show();
            try {
                requestUnrestrictedBattery.launch(
                        new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + pkg)));
            }
            catch (Exception e) {
                // Some ROMs don't offer the direct dialog; the system-wide list is always there.
                requestUnrestrictedBattery.launch(
                        new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
            return false;
        }

        private void startBackgroundSync() {
            requireActivity().startService(new Intent(getActivity(), UnisonService.class));
            requireActivity().finish();
        }

        void setRunEnabled(boolean enabled) {
            setEnabled("run_once", enabled);
            setEnabled("run_background", enabled);
            setEnabled("start_boot", enabled);
        }

        // The preference tree is split over two screens, so any given key is absent from one of
        // them — findPreference returns null there rather than throwing.
        private void setEnabled(String key, boolean enabled) {
            Preference p = findPreference(key);
            if (p != null) p.setEnabled(enabled);
        }

        private void setSummary(String key, String name, String prompt) {
            Preference p = findPreference(key);
            if (p != null) p.setSummary(name != null ? name : prompt);
        }

        // A raw-filesystem browser (java.io.File) shown in a dialog, used instead of SAF to pick
        // the profile. Lists the folder's entries (directories first, alphabetical), lets the user
        // descend into folders or step up to the parent, and imports a tapped file. Reads work
        // because the caller ensured All-files access; an unreadable folder just lists empty.
        private void browseForProfile(final File dir) {
            File[] listing = dir.listFiles();
            List<File> entries = new ArrayList<>();
            if (listing != null) Collections.addAll(entries, listing);
            Collections.sort(entries, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });

            final List<String> labels = new ArrayList<>();
            final List<File> targets = new ArrayList<>();
            File root = Environment.getExternalStorageDirectory();
            if (!dir.equals(root) && dir.getParentFile() != null) {
                labels.add("../");
                targets.add(dir.getParentFile());
            }
            for (File f : entries) {
                labels.add(f.isDirectory() ? f.getName() + "/" : f.getName());
                targets.add(f);
            }

            new AlertDialog.Builder(requireContext())
                    .setTitle(dir.getAbsolutePath())
                    .setItems(labels.toArray(new String[0]), (d, which) -> {
                        File chosen = targets.get(which);
                        if (chosen.isDirectory()) browseForProfile(chosen);
                        else importConfig(chosen);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }

        // Imports the chosen profile file as .unison/default.prf (the name unison loads for the
        // "default" profile), regardless of the source file's name. Only this one file is copied,
        // so unison "include" directives that pull in sibling profiles are not supported. The raw
        // source path is remembered (config_path) so the copy is refreshed on every launch. On a
        // failed read the previous copy is left in place. Run buttons enable only once
        // .unison/default.prf is present.
        private void importConfig(File src) {
            // Drop any files a previous *folder* import brought in (tracked in config_files) so
            // stale include files don't linger, without touching unison's own runtime state.
            File unisonDir = new File(requireContext().getFilesDir(), ".unison");
            for (String prev : prefs().getStringSet("config_files", Collections.emptySet())) {
                new File(unisonDir, prev).delete();
            }

            try {
                copyFile(src, defaultPrf());
                prefs().edit()
                        .putString("config_path", src.getAbsolutePath())
                        .putString("config_name", src.getName())
                        .putStringSet("config_files", Collections.singleton("default.prf"))
                        .apply();
            }
            catch (IOException e) {
                Log.e("Unison", "Could not import profile " + src + ": " + e.getMessage());
            }

            setRunEnabled(defaultPrf().exists());
            updateSummaries();
        }

        // Imports the picked private key as .ssh/id_key. The bundled ssh is OpenSSH, so the key is
        // used verbatim — no conversion step — but it still lands in a scratch file that is only
        // swapped over the real one once it looks usable, so a failed re-import can't destroy a
        // working key. ssh refuses to read a key that anyone else can, hence the perms.
        private void importKey(Uri uri, boolean persist) {
            if (persist) persistPick(uri, "key_uri", "key_name");
            File filesDir = requireContext().getFilesDir();
            File tmp = new File(filesDir, ".ssh/id_key.new");
            File dest = new File(filesDir, ".ssh/id_key");
            try {
                copy(uri, tmp);
                String problem = keyProblem(tmp);
                if (problem != null) {
                    Log.e("Unison", "Rejected key: " + problem);
                    // Only when the user just picked it: the launch-time re-import runs before
                    // anyone is looking, and would toast on every start.
                    if (persist) {
                        Toast.makeText(getContext(), problem, Toast.LENGTH_LONG).show();
                    }
                }
                else {
                    tmp.setReadable(false, false);
                    tmp.setWritable(false, false);
                    tmp.setReadable(true, true);
                    tmp.setWritable(true, true);
                    dest.delete();
                    tmp.renameTo(dest);
                }
            }
            catch (Exception e) {
                Log.e("Unison", "Could not import key: " + e.getMessage());
            }
            finally {
                tmp.delete();
            }
            updateSummaries();
        }

        // Checks at import time what would otherwise surface mid-sync as an opaque "Permission
        // denied (publickey)" in the log: the wrong file, or a key ssh cannot use unattended.
        // Returns null when the key looks fine, else a message to show the user.
        private String keyProblem(File key) throws IOException {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(key)))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            String text = sb.toString();
            if (!text.contains("PRIVATE KEY-----")) {
                return "That file is not an SSH private key";
            }
            // BatchMode=yes means ssh can never ask for a passphrase, and there is no tty to ask on.
            boolean encrypted = text.contains("-----BEGIN OPENSSH PRIVATE KEY-----")
                    ? opensshEncrypted(text)
                    : text.contains("ENCRYPTED");   // PEM says so in a header: Proc-Type: 4,ENCRYPTED
            return encrypted ? "That key is passphrase-protected; use a key without one" : null;
        }

        // Whether an OPENSSH-format key is encrypted, which unlike PEM is not visible in the
        // armour: the base64 blob is "openssh-key-v1\0" followed by a length-prefixed cipher
        // name, and that name is "none" exactly when there is no passphrase.
        private boolean opensshEncrypted(String armour) {
            StringBuilder b64 = new StringBuilder();
            for (String line : armour.split("\n")) {
                if (!line.startsWith("-----")) b64.append(line.trim());
            }
            byte[] blob;
            try {
                blob = Base64.decode(b64.toString(), Base64.DEFAULT);
            }
            catch (IllegalArgumentException e) {
                return false;   // unreadable; let ssh have the final say
            }
            byte[] magic = "openssh-key-v1\0".getBytes(StandardCharsets.UTF_8);
            if (blob.length < magic.length + 4) return false;
            for (int i = 0; i < magic.length; i++) {
                if (blob[i] != magic[i]) return false;
            }
            int p = magic.length;
            int len = ((blob[p] & 0xff) << 24) | ((blob[p + 1] & 0xff) << 16)
                    | ((blob[p + 2] & 0xff) << 8) | (blob[p + 3] & 0xff);
            p += 4;
            if (len < 0 || p + len > blob.length) return false;
            return !"none".equals(new String(blob, p, len, StandardCharsets.UTF_8));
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
            setSummary("config_file", prefs().getString("config_name", null),
                    "Tap to choose a Unison profile (default.prf)");
            setSummary("key_file", prefs().getString("key_name", null),
                    "Tap to choose an OpenSSH private key");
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

        private void copyFile(File src, File dest) throws IOException {
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }

    }
}
