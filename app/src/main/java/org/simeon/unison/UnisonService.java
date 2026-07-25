package org.simeon.unison;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Notification;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.lang.Runtime;
import java.lang.Thread;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.Timer;
import java.util.TimerTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UnisonService extends Service {

    public static final int PROC_INACTIVE = 0;
    public static final int PROC_RUNNING = 1;
    public static final int PROC_PAUSED = 2;
    public static final int PROC_FINISHED = 3;

    private java.lang.Process proc;
    private int procStatus = PROC_INACTIVE;

    String rootDir;
    private LinkedList<String> recentChanges = new LinkedList<>();
    Pattern rootPattern = Pattern.compile("Connected \\[\\/\\/.*\\/\\/(.*) ->.*");
    Pattern filePattern = Pattern.compile("\\[END\\] (\\w+)ing (file )?(.*)");

    NotificationManager notifyManager;
    Notification.Builder notifyBuilder;
    private static final int NOTIFY_ID = 1;

    boolean disconnected = false;

    private static final int INIT_RECONNECT_DELAY = 1000;
    private static final int SUBSQ_RECONNECT_DELAY = 10000;

    Timer reconnectTimer = new Timer();

    private static final int STATUS_STARTED = 0;
    private static final int STATUS_LOOKING = 1;
    private static final int STATUS_WORKING = 2;
    private static final int STATUS_SYNCHRONIZED = 3;
    private static final int STATUS_INCOMPLETE = 4;
    private static final int STATUS_ERROR = 5;
    private static final int STATUS_KEY_ERROR = 6;
    private static final int STATUS_LOST_CONNECTION = 7;

    HashMap<String, Integer> statusMsg = new HashMap<String, Integer>() {{
        put("Connected", STATUS_STARTED);
        put("Looking for changes", STATUS_LOOKING);
        put("started propagating changes", STATUS_WORKING);
        put("Nothing to do", STATUS_SYNCHRONIZED);
        put("Synchronization complete", STATUS_SYNCHRONIZED);
        put("[END]", STATUS_SYNCHRONIZED);
        put("Synchronization incomplete", STATUS_INCOMPLETE);
        put("Fatal error:", STATUS_ERROR);
        put("Failed loading keyfile", STATUS_KEY_ERROR);
        put("Lost connection with the server", STATUS_LOST_CONNECTION);
    }};

    private final OutputServiceBinder binder = new OutputServiceBinder(this);

    private final NetworkReceiver networkReceiver = new NetworkReceiver();

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    // Registered here rather than in onStartCommand: that runs once per startService() and once
    // more per START_STICKY restart, so registering there stacked up a receiver per call and
    // leaked all of them at teardown. onCreate/onDestroy is the one pairing the service gets.
    @Override
    public void onCreate() {
        super.onCreate();
        registerReceiver(networkReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        acquireLocks();
    }

    // -repeat watch holds one ssh connection open across sync passes, idle most of the time, and
    // an idle connection is exactly what the device kills when it sleeps: light doze (15 s after
    // screen-off on some devices) suspends the app's network, Android destroys its sockets, and
    // ssh reads ECONNABORTED — "Software caused connection abort", then unison exits. Every such
    // drop in unison.log followed a "Nothing to do" line; none happened mid-transfer. A partial
    // wake lock keeps the CPU (and so the connection, and the reconnect Timer) alive, at the cost
    // of the device no longer deep-sleeping while the service runs.
    //
    // The Wi-Fi lock is the same idea for the radio, but expect nothing from it on a current
    // release: WIFI_MODE_FULL_HIGH_PERF is deprecated as of API 34 and the framework silently
    // files it as WIFI_MODE_FULL_LOW_LATENCY, which is only *active* while the holder is
    // foreground with the screen on — i.e. never, for this service. Measured on Android 16:
    // `dumpsys wifi` shows `WifiLock{unison:sync type=4 …}` under "0 full high perf, 2 full low
    // latency", with `UidRec{… isFg=false, isFgExempt=false, isScreenExempt=false}`. It is kept
    // for API 28-33, where HIGH_PERF still does what it says.
    //
    // Neither lock helps if the app is battery-optimised — Doze withholds network from a
    // non-exempt app whatever it holds — which is why MainActivity asks for the exemption before
    // starting this service.
    private void acquireLocks() {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "unison:sync");
        wakeLock.acquire();

        WifiManager wifi = (WifiManager)
                getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "unison:sync");
        wifiLock.acquire();
    }

    private void releaseLocks() {
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    public int getProcStatus() {
        return procStatus;
    }

    // Read live rather than cached at service start: the service outlives a single
    // onStartCommand call (START_STICKY, -repeat watch), but toggling this preference
    // never restarts it, so a cached value could never see a later flip of the switch.
    private boolean autoRestartEnabled() {
        return PreferenceManager.getDefaultSharedPreferences(getApplicationContext())
                .getBoolean("auto_restart", false);
    }

    public void quit() {
        if (proc != null) proc.destroy();
        reconnectTimer.cancel();
        procStatus = PROC_INACTIVE;
    }

    // Nothing else reaps the unison process. quit() only runs from ControlActivity's stop
    // button, so any other teardown (stopService, a system kill) would leave the -repeat watch
    // process alive forever, syncing with no service to control it — and START_STICKY would
    // then start a second one alongside it.
    @Override
    public void onDestroy() {
        super.onDestroy();
        unregisterReceiver(networkReceiver);
        releaseLocks();
        quit();
    }

    public void pause() {
        if (procStatus != PROC_RUNNING) return;
        try {
            int pid = Util.getProcessPid(proc);
            if (pid != 0) {
                Runtime.getRuntime().exec(new String[]{"kill", "-STOP", Integer.toString(pid)});
                notifyBuilder.setSmallIcon(R.drawable.wait);
                notifyManager.notify(NOTIFY_ID, notifyBuilder.build());
                procStatus = PROC_PAUSED;
                binder.broadcastStatus();
            }
        }
        catch (IOException e) {
        }
        binder.broadcastStatus();
    }

    public void resume() {
        if (procStatus != PROC_PAUSED) return;
        try {
            int pid = Util.getProcessPid(proc);
            if (pid != 0) {
                Runtime.getRuntime().exec(new String[]{"kill", "-CONT", Integer.toString(pid)});
                notifyBuilder.setSmallIcon(R.drawable.good);
                notifyManager.notify(NOTIFY_ID, notifyBuilder.build());
                procStatus = PROC_RUNNING;
            }
        }
        catch (IOException e) {
        }
        binder.broadcastStatus();
    }

    public ArrayList<String> getRecentChanges() {
        return new ArrayList<String>(recentChanges);
    }

    public String getRootDir() {
        return rootDir;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);

        Intent notifyIntent = new Intent(this, ControlActivity.class);
        notifyIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        PendingIntent notifyPendingIntent = PendingIntent.getActivity(
                this, 0, notifyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        notifyManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Util.ensureNotificationChannel(this);
        notifyBuilder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, Util.NOTIFY_CHANNEL_ID)
                : new Notification.Builder(this);
        notifyBuilder.setContentTitle("Unison")
                .setSmallIcon(R.drawable.wait)
                .setContentText("Starting...")
                .setContentIntent(notifyPendingIntent);

        startForeground(NOTIFY_ID, notifyBuilder.build());

        new Thread() {
            @Override
            public void run() {
                startProcess();
            }
        }.start();

        return Service.START_STICKY;
    }

    private void startProcess() {
        try {
            procStatus = PROC_RUNNING;
            binder.broadcastStatus();

            proc = Runtime.getRuntime().exec(
                    // -repeat watch keeps this process alive across sync passes, so the stderr
                    // loop below (and thus status/notification updates) runs for the service's
                    // lifetime; unison finds ./unison-fsmonitor via PATH.
                    new String[]{"./unison", "default", "-batch", "-ignorelocks",
                            "-sshargs", Util.sshArgs(getFilesDir()),
                            "-perms", "0", "-dontchmod", "-repeat", "watch",},
                    // bundled .so live in nativeLibraryDir, the only app-owned dir SELinux lets us map PROT_EXEC
                    new String[]{"HOME=" + getFilesDir(), "PATH=" + getFilesDir(),
                            "LD_LIBRARY_PATH=" + getApplicationInfo().nativeLibraryDir},
                    getFilesDir());

            Util.drain(proc.getInputStream());  // discard stdout so its pipe can't fill and hang unison
            BufferedReader errRead = new BufferedReader(new InputStreamReader(proc.getErrorStream()));
            Writer logWrite = Util.openLog(this);
            try {
                String line;
                while ((line = errRead.readLine()) != null) {
                    logWrite.write(line + '\n');
                    logWrite.flush();
                    processEvent(line);
                    binder.broadcastUpdate(line + '\n');
                }
            }
            finally {
                logWrite.close();
                errRead.close();
            }
        }
        catch (IOException e) {
            Log.e("Unison", e.getMessage());
        }
    }

    private void processEvent(String line) {
        Log.i("Unison", line);

        for (String msg : statusMsg.keySet()) {
            if (line.contains(msg)) {
                int status = statusMsg.get(msg);

                switch (status) {
                    case STATUS_STARTED:
                        Matcher rootMatcher = rootPattern.matcher(line);
                        if (rootMatcher.matches()) {
                            rootDir = rootMatcher.group(1);
                        }
                    case STATUS_LOOKING:
                        notifyBuilder.setSmallIcon(R.drawable.wait)
                                .setContentText(getStatusMsg("Looking for changes"));
                        break;
                    case STATUS_WORKING:
                        notifyBuilder.setSmallIcon(R.drawable.sync1)
                                .setContentText(getStatusMsg("Propagating changes"));
                        break;
                    case STATUS_SYNCHRONIZED:
                        notifyBuilder.setSmallIcon(R.drawable.good)
                                .setContentText(getStatusMsg("Up-to-date"));
                        Matcher fileMatcher = filePattern.matcher(line);
                        if (fileMatcher.matches()) {
                            String fileAction = fileMatcher.group(1) + "ing";
                            String filePath = fileMatcher.group(3);
                            fileAction = fileAction
                                    .replace("Updating", "Updated")
                                    .replace("Deleting", "Deleted")
                                    .replace("Copying", "Copied");
                            recentChanges.push(getStatusMsg(fileAction + " " + filePath));
                        }
                        break;
                    case STATUS_INCOMPLETE:
                        notifyBuilder.setSmallIcon(R.drawable.warning)
                                .setContentText(getStatusMsg("Synchronization incomplete. See status..."));
                        break;
                    case STATUS_LOST_CONNECTION:
                        procStatus = PROC_FINISHED;
                        notifyBuilder.setSmallIcon(R.drawable.disconnected)
                                .setContentText(getStatusMsg("Disconnected"));
                        disconnected = true;
                        if (autoRestartEnabled()) {
                            reconnectTimer = new Timer();
                            reconnectTimer.schedule(new TimerTask() {
                                @Override
                                public void run() {
                                    reconnect();
                                }
                            }, INIT_RECONNECT_DELAY, SUBSQ_RECONNECT_DELAY);
                        }
                        break;
                    case STATUS_KEY_ERROR:
                        procStatus = PROC_FINISHED;
                        notifyBuilder.setSmallIcon(R.drawable.error)
                                .setContentText(getStatusMsg("Fatal error: Invalid key file."));
                        stopForeground(false);
                        break;
                    case STATUS_ERROR:
                        procStatus = PROC_FINISHED;
                        notifyBuilder.setSmallIcon(R.drawable.error)
                                .setContentText(getStatusMsg("Fatal error. See status..."));
                        break;
                }

                binder.broadcastStatus();

                notifyManager.notify(NOTIFY_ID, notifyBuilder.build());

                break;
            }
        }
    }

    private String getStatusMsg(String inner) {
        DateFormat dateFormat = new SimpleDateFormat("[HH:mm:ss] ");
        return dateFormat.format(Calendar.getInstance().getTime()) + inner;
    }

    public void reconnect() {
        if (Util.networkConnected(getApplicationContext())) {
            reconnectTimer.cancel();
            disconnected = false;
            proc.destroy();
            notifyBuilder.setSmallIcon(R.drawable.wait).setContentText("Starting...");
            notifyManager.notify(NOTIFY_ID, notifyBuilder.build());
            startProcess();
        }
    }

    public class NetworkReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (autoRestartEnabled() && disconnected && Util.networkConnected(getApplicationContext())) {
                reconnectTimer.cancel();
                reconnectTimer = new Timer();
                reconnectTimer.schedule(new TimerTask() {
                    @Override
                    public void run() {
                        reconnect();
                    }
                }, 0, SUBSQ_RECONNECT_DELAY);
            }
        }
    }
}
