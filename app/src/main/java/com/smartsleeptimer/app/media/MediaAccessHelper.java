package com.smartsleeptimer.app.media;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationManagerCompat;

import java.util.Set;

/**
 * Helper utility to inspect and request Android Notification Listener access,
 * battery optimization exemption, and exact alarm permission for reliable
 * countdown and media stopping even when the phone is locked.
 */
public final class MediaAccessHelper {

    private MediaAccessHelper() {
        // Utility class
    }

    /**
     * Checks whether the user has enabled notification listener access for this app in Android Settings.
     */
    public static boolean isNotificationListenerAccessGranted(@NonNull Context context) {
        Set<String> enabledPackages = NotificationManagerCompat.getEnabledListenerPackages(context);
        return enabledPackages.contains(context.getPackageName());
    }

    /**
     * Creates an intent directed to the system settings page where the user can grant
     * notification listener access.
     */
    @NonNull
    public static Intent createNotificationListenerSettingsIntent() {
        return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
    }

    /**
     * Returns the ComponentName for the app's MediaNotificationListenerService.
     */
    @NonNull
    public static ComponentName getNotificationListenerComponentName(@NonNull Context context) {
        return new ComponentName(context, MediaNotificationListenerService.class);
    }

    /**
     * Checks whether the app is exempted from Doze/OEM battery restrictions.
     */
    public static boolean isIgnoringBatteryOptimizations(@NonNull Context context) {
        try {
            PowerManager pm = (PowerManager) context.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Opens system battery optimization list or app battery settings so OEMs (e.g. Vivo/iQOO/Xiaomi)
     * do not kill background services when the screen is locked.
     */
    @NonNull
    public static Intent createBatteryOptimizationSettingsIntent(@NonNull Context context) {
        Intent batteryIntent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        if (batteryIntent.resolveActivity(context.getPackageManager()) != null) {
            return batteryIntent;
        }
        Intent appDetailsIntent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        appDetailsIntent.setData(Uri.fromParts("package", context.getPackageName(), null));
        return appDetailsIntent;
    }

    /**
     * Checks whether exact alarms can be scheduled on Android 12+.
     */
    public static boolean canScheduleExactAlarms(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        try {
            AlarmManager am = (AlarmManager) context.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
            return am == null || am.canScheduleExactAlarms();
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Creates an intent to request Exact Alarm permission on Android 12+ if revoked.
     */
    @NonNull
    public static Intent createExactAlarmSettingsIntent(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            intent.setData(Uri.fromParts("package", context.getPackageName(), null));
            return intent;
        }
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.getPackageName(), null));
    }

    /**
     * Checks whether Display-over-other-apps permission is granted (allows returning to Home screen
     * from background on Android 10+ to stop foreground looping videos like Instagram Reels).
     */
    public static boolean canDrawOverlays(@NonNull Context context) {
        try {
            return Settings.canDrawOverlays(context.getApplicationContext());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Opens system settings to grant Display-over-other-apps permission for this app.
     */
    @NonNull
    public static Intent createOverlayPermissionSettingsIntent(@NonNull Context context) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
        intent.setData(Uri.fromParts("package", context.getPackageName(), null));
        return intent;
    }

    /**
     * Returns true only when the screen is awake and unlocked (safe for Home-screen exit).
     */
    public static boolean isScreenInteractiveAndUnlocked(@NonNull Context context) {
        try {
            Context appCtx = context.getApplicationContext();
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) appCtx.getSystemService(Context.KEYGUARD_SERVICE);
            boolean interactive = pm == null || pm.isInteractive();
            boolean locked = km != null && km.isKeyguardLocked();
            return interactive && !locked;
        } catch (Exception e) {
            return false;
        }
    }
}
