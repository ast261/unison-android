package org.simeon.unison;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;


import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;

public class SingleRunService extends Service {

    private java.lang.Process proc;

    private static final int NOTIFY_ID = 1;

    private final OutputServiceBinder binder = new OutputServiceBinder(this);

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return super.onStartCommand(intent, flags, startId);
    }

    @Override
    public IBinder onBind(Intent intent) {
        Intent notifyIntent = new Intent(this, ServiceOutputActivity.class);
        notifyIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        PendingIntent notifyPendingIntent = PendingIntent.getActivity(
                this, 0, notifyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationManager notifyManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Util.ensureNotificationChannel(this);
        Notification.Builder notifyBuilder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, Util.NOTIFY_CHANNEL_ID)
                : new Notification.Builder(this);
        notifyBuilder.setContentTitle("Unison")
                .setSmallIcon(R.drawable.wait)
                .setContentText("Unison is running")
                .setContentIntent(notifyPendingIntent);

        startForeground(NOTIFY_ID, notifyBuilder.build());

        new Thread() {
            public void run() {
                startProcess();
                // Tell bound clients the run is over. stopSelf() below cannot actually stop a
                // bound-only service, so without this a client has no way to know it should let go
                // — and since onBind (not onStartCommand) is what runs unison, and it fires once
                // per service instance, nothing would ever start a second sync.
                binder.broadcastStatus();
                stopForeground(true);
                stopSelf();
            }
        }.start();

        return binder;
    }

    private void startProcess() {
        try {
            proc = Runtime.getRuntime().exec(
                    new String[]{"./unison", "default", "-batch", "-ignorelocks",
                                 "-sshargs", Util.sshArgs(getFilesDir()),
                                 "-perms", "0", "-dontchmod"},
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
                    Log.i("Unison", line);
                    logWrite.write(line + '\n');
                    logWrite.flush();
                    binder.broadcastUpdate(line + '\n');
                    if (line.contains("Failed loading keyfile")) {
                        break;
                    }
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
}
