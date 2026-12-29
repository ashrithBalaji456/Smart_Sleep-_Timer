package com.smartsleeptimer.app.service;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.smartsleeptimer.app.media.MediaControlManager;

/**
 * BroadcastReceiver triggered by AlarmManager.setExactAndAllowWhileIdle() when the countdown deadline expires,
 * as well as by the completion notification's "Restore Volume" action.
 * Acquires a partial WakeLock before routing alarm expiration to SleepTimerService so the CPU
 * stays awake across Doze/lock-screen until media stopping completes.
 */
public class TimerCompletionReceiver extends BroadcastReceiver {

    private static final String TAG = "TimerCompletionReceiver";
    public static final String ACTION_ALARM_COMPLETED = "com.smartsleeptimer.app.ACTION_ALARM_COMPLETED";
    public static final String ACTION_RESTORE_VOLUME = "com.smartsleeptimer.app.ACTION_RESTORE_VOLUME";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }

        String action = intent.getAction();
        if (ACTION_ALARM_COMPLETED.equals(action)) {
            Log.i(TAG, "AlarmManager completion trigger received under idle/Doze mode.");
            SleepTimerService.acquireCompletionWakeLock(context);

            Intent serviceIntent = new Intent(context, SleepTimerService.class);
            serviceIntent.setAction(SleepTimerService.ACTION_EXPIRE);
            try {
                ContextCompat.startForegroundService(context, serviceIntent);
            } catch (Exception e) {
                Log.e(TAG, "Error routing alarm completion to service: " + e.getMessage());
                SleepTimerService.releaseCompletionWakeLock();
            }
        } else if (ACTION_RESTORE_VOLUME.equals(action)) {
            int restoredPct = MediaControlManager.restoreMutedVolume(context);
            SleepTimerService.notifyVolumeStateChanged();

            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(SleepTimerService.NOTIFICATION_ID_COMPLETION);
            }
            if (restoredPct > 0) {
                Toast.makeText(context, "Media volume restored to " + restoredPct + "%", Toast.LENGTH_SHORT).show();
            }
        }
    }
}
