/*
 *     Unison Android App
 *     Copyright (C) 2019 Simeon Krastnikov
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.simeon.unison;

import android.app.ActivityManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.lang.reflect.Field;
import java.util.Date;

import static android.content.Context.ACTIVITY_SERVICE;

public final class Util {

    // Shared notification channel for the foreground sync services. Android 8+ (API 26)
    // rejects foreground-service notifications that have no channel ("Bad notification for
    // startForeground"), so both services must post through this channel.
    // v2: the original "unison_sync" channel was IMPORTANCE_LOW, which makes the notification
    // silent — and since Android 11 silent notifications are kept out of the status bar, so the
    // sync status icon was never visible. A channel's importance is locked once created, so
    // raising it needs a new id. DEFAULT restores the icon; the sound is cleared instead, since
    // processEvent() re-notifies on every status change and each one would otherwise chime.
    public static final String NOTIFY_CHANNEL_ID = "unison_sync_v2";

    public static void ensureNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(NOTIFY_CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                    NOTIFY_CHANNEL_ID, "Unison sync", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setSound(null, null);
            channel.enableVibration(false);
            nm.createNotificationChannel(channel);
        }
        // Drop the v1 channel so upgrades don't show a stale, unused "Unison sync" entry in the
        // system notification settings. No-op once it's gone.
        nm.deleteNotificationChannel("unison_sync");
    }

    public static boolean isServiceRunning(Context context, Class<?> cls) {
        ActivityManager am = (ActivityManager) context.getSystemService(ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo info : am.getRunningServices(Integer.MAX_VALUE)) {
            if (info.service.getClassName().equals(cls.getName()))
                return true;
        }
        return false;
    }

    public static boolean networkConnected(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo activeNetwork = cm.getActiveNetworkInfo();
        return activeNetwork != null && activeNetwork.isConnectedOrConnecting();
    }

    public static int getProcessPid(Process proc) {
        // A ridiculously hacky way to get the PID of process
        Field field;
        try {
            field = proc.getClass().getDeclaredField("pid");
        }
        catch (NoSuchFieldException e) {
            return 0;
        }
        try {
            field.setAccessible(true);
            int pid = (int) field.get(proc);
            field.setAccessible(false);
            return pid;
        }
        catch (IllegalAccessException e) {
            return 0;
        }
    }

    // The value for unison's -sshargs, i.e. the extra flags it puts on the ssh command line for
    // an ssh:// root. unison splits this on whitespace, so no path here may contain a space —
    // filesDir never does. Absolute paths throughout, because "~" is worse than useless on
    // Android: bionic synthesises a passwd entry whose pw_dir is /data, which the app cannot
    // write, and the ssh client reads its identity/known_hosts paths from there, not from $HOME.
    //   IdentitiesOnly      only the imported key, never some default identity that happens to exist
    //   BatchMode           there is no tty, so a passphrase or password prompt must fail, not hang
    //   StrictHostKeyChecking=accept-new
    //                       pin the server's key on first contact and refuse it if it ever changes
    //                       (Dropbear's -y, which this replaces, could only accept blindly)
    static String sshArgs(File filesDir) {
        return "-i " + filesDir + "/.ssh/id_key"
                + " -o IdentitiesOnly=yes"
                + " -o BatchMode=yes"
                + " -o StrictHostKeyChecking=accept-new"
                + " -o UserKnownHostsFile=" + filesDir + "/.ssh/known_hosts";
    }

    // Opens filesDir/unison.log (the file the "View log file" screen reads) for appending
    // unison's stderr output, writing a timestamped run header first. The file is truncated
    // when it grows past a cap so it can't grow without bound across background reconnects.
    static Writer openLog(Context context) throws IOException {
        File log = new File(context.getFilesDir(), "unison.log");
        boolean append = log.length() < 512 * 1024;
        Writer writer = new BufferedWriter(new FileWriter(log, append));
        writer.write("---- unison started " + new Date() + " ----\n");
        writer.flush();
        return writer;
    }

    // Continuously reads and discards a process stream on a daemon thread. unison writes its
    // progress meter to stdout; the app only reads stderr, so an undrained stdout pipe fills its
    // ~64 KiB kernel buffer on a long/large sync, blocking unison's write() forever (and, since
    // unison is single-threaded, freezing stderr too) — a hard hang with no "Lost connection".
    // Draining stdout to nowhere prevents that. The thread ends at EOF when the process exits.
    static void drain(final InputStream in) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            try {
                while (in.read(buf) != -1) { /* discard */ }
            }
            catch (IOException ignored) {
                // Stream closed as the process exits; nothing to do.
            }
        }, "unison-stdout-drain");
        t.setDaemon(true);
        t.start();
    }

}
