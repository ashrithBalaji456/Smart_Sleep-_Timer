package com.smartsleeptimer.app.media;

import android.media.AudioManager;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java decision and calculation helper for universal media stopping escalation,
 * active-call safety checks, and smooth STREAM_MUSIC fade steps.
 */
public final class MediaStopPlanner {

    public enum StopTier {
        MEDIA_SESSION,
        MEDIA_KEY,
        AUDIO_FOCUS,
        EXIT_HOME,
        VOLUME_MUTE,
        DONE,
        FAILED
    }

    private MediaStopPlanner() {
        // Utility class
    }

    /**
     * Returns true if the phone is currently in a voice/VoIP call or ringing,
     * where taking audio focus or muting media would be disruptive.
     */
    public static boolean isPhoneCallActive(int audioMode) {
        return audioMode == AudioManager.MODE_IN_CALL
                || audioMode == AudioManager.MODE_IN_COMMUNICATION
                || audioMode == AudioManager.MODE_RINGTONE;
    }

    /**
     * Returns true when either an active MediaSession is playing or AudioManager reports music active.
     */
    public static boolean isAnyMediaActive(boolean anySessionPlaying, boolean isMusicActive) {
        return anySessionPlaying || isMusicActive;
    }

    /**
     * Determines the next escalation tier given what has already been attempted and whether
     * media/audio is still active.
     */
    @NonNull
    public static StopTier determineNextTier(
            boolean hasPlayingSession,
            boolean isMusicActive,
            boolean hasNotificationAccess,
            @NonNull StopTier lastAttemptedTier,
            boolean autoMuteEnabled,
            boolean isVolumeFixed
    ) {
        return determineNextTier(
                hasPlayingSession,
                isMusicActive,
                hasNotificationAccess,
                lastAttemptedTier,
                false,
                autoMuteEnabled,
                isVolumeFixed
        );
    }

    /**
     * Determines the next escalation tier including optional foreground Home-exit
     * for looping screen-on video apps (such as Instagram Reels or Shorts).
     */
    @NonNull
    public static StopTier determineNextTier(
            boolean hasPlayingSession,
            boolean isMusicActive,
            boolean hasNotificationAccess,
            @NonNull StopTier lastAttemptedTier,
            boolean canExitToHome,
            boolean autoMuteEnabled,
            boolean isVolumeFixed
    ) {
        boolean stillActive = isAnyMediaActive(hasPlayingSession, isMusicActive);
        if (!stillActive) {
            return lastAttemptedTier == StopTier.MEDIA_SESSION
                    || lastAttemptedTier == StopTier.MEDIA_KEY
                    || lastAttemptedTier == StopTier.AUDIO_FOCUS
                    || lastAttemptedTier == StopTier.EXIT_HOME
                    || lastAttemptedTier == StopTier.VOLUME_MUTE
                    ? StopTier.DONE
                    : StopTier.FAILED;
        }

        switch (lastAttemptedTier) {
            case MEDIA_SESSION:
                return StopTier.MEDIA_KEY;
            case MEDIA_KEY:
                return StopTier.AUDIO_FOCUS;
            case AUDIO_FOCUS:
                if (canExitToHome) {
                    return StopTier.EXIT_HOME;
                }
                if (autoMuteEnabled && !isVolumeFixed) {
                    return StopTier.VOLUME_MUTE;
                }
                return StopTier.FAILED;
            case EXIT_HOME:
                if (autoMuteEnabled && !isVolumeFixed) {
                    return StopTier.VOLUME_MUTE;
                }
                return StopTier.FAILED;
            case VOLUME_MUTE:
            case DONE:
            case FAILED:
                return StopTier.FAILED;
            default:
                if (hasNotificationAccess && hasPlayingSession) {
                    return StopTier.MEDIA_SESSION;
                }
                return StopTier.MEDIA_KEY;
        }
    }

    /**
     * Computes monotonically decreasing volume levels ending at 0 for a smooth fade-out.
     */
    @NonNull
    public static List<Integer> computeVolumeFadeSteps(int startVolume, int stepCount) {
        if (startVolume <= 0) {
            return Collections.emptyList();
        }
        int steps = Math.max(1, stepCount);
        List<Integer> levels = new ArrayList<>();
        int lastAdded = startVolume;
        for (int i = 1; i <= steps; i++) {
            int nextLevel = (int) Math.floor(startVolume * (1.0 - ((double) i / steps)));
            if (i == steps) {
                nextLevel = 0;
            }
            if (nextLevel < lastAdded) {
                levels.add(nextLevel);
                lastAdded = nextLevel;
            }
        }
        if (levels.isEmpty() || levels.get(levels.size() - 1) != 0) {
            levels.add(0);
        }
        return levels;
    }

    /**
     * Converts stream volume index to integer percentage [0, 100].
     */
    public static int toVolumePercent(int volume, int maxVolume) {
        if (maxVolume <= 0 || volume <= 0) {
            return 0;
        }
        int pct = (int) Math.round((volume * 100.0) / maxVolume);
        return Math.max(0, Math.min(100, pct));
    }

    /**
     * Clamps target volume into [0, maxVolume].
     */
    public static int clampVolume(int targetVolume, int maxVolume) {
        if (maxVolume <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(maxVolume, targetVolume));
    }
}
