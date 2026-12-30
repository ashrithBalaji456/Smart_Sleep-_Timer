package com.smartsleeptimer.app.media;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.smartsleeptimer.app.util.TimerPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manages detection, manual testing, and automatic timer completion stopping
 * across both MediaSession apps (Spotify, YouTube, Amazon Music) and restricted or
 * non-session apps (Prime Video, Audible, devotional/Bhagavad Gita players, WebViews).
 *
 * Uses a 4-tier escalation pipeline:
 * 1. MediaController.TransportControls (all active playing sessions) + session media keys
 * 2. System-wide AudioManager media key dispatch (KEYCODE_MEDIA_PAUSE / KEYCODE_MEDIA_STOP)
 * 3. Universal AudioFocus takeover (AUDIOFOCUS_GAIN + brief silent AudioTrack frame)
 * 4. Optional graceful STREAM_MUSIC volume fade & mute fallback with one-tap volume restore
 */
public class MediaControlManager {

    private static final String TAG = "MediaControlManager";

    private static final long TIER1_SESSION_TIMEOUT_MS = 500L;
    private static final long TIER2_KEY_STOP_DELAY_MS = 200L;
    private static final long TIER2_VERIFY_TIMEOUT_MS = 450L;
    private static final long TIER3_SILENT_TRACK_DURATION_MS = 300L;
    private static final long TIER3_FOCUS_VERIFY_DELAY_MS = 1100L;
    private static final long TIER_HOME_VERIFY_DELAY_MS = 600L;
    private static final int TIER4_FADE_STEPS = 6;
    private static final long TIER4_FADE_STEP_DELAY_MS = 130L;

    private static volatile boolean isAppUiForeground = false;

    public static void setAppUiForeground(boolean foreground) {
        isAppUiForeground = foreground;
    }

    public static final String SYNTHETIC_AUDIO_PACKAGE = "android.media.audio_active";
    public static final String SYNTHETIC_AUDIO_APP_NAME = "Active Media Audio";

    public interface MediaControlListener {
        void onSessionDetected(@Nullable MediaSessionInfo sessionInfo);
        void onControlResult(@NonNull MediaControlResult result);
        void onPermissionStatusChanged(boolean isGranted);
    }

    public interface OnCompletionMediaPauseListener {
        void onCompletionResult(@NonNull MediaControlResult result);
    }

    private final Context appContext;
    private final Handler mainHandler;
    private final MediaSessionManager mediaSessionManager;
    private final AudioManager audioManager;
    private final TimerPreferences preferences;
    private final ComponentName listenerComponent;
    private MediaControlListener listener;

    private boolean isListenerRegistered = false;
    private final AtomicLong activeRunId = new AtomicLong(0L);
    private final AtomicReference<AudioTrack> activeSilentTrack = new AtomicReference<>();
    private final AtomicReference<AudioFocusRequest> activeFocusRequest = new AtomicReference<>();

    private final MediaSessionManager.OnActiveSessionsChangedListener activeSessionsListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(@Nullable List<MediaController> controllers) {
                    mainHandler.post(() -> {
                        MediaSessionInfo sessionInfo = buildPrimaryOrAudioSessionInfo(controllers);
                        if (listener != null) {
                            listener.onSessionDetected(sessionInfo);
                        }
                    });
                }
            };

    public MediaControlManager(@NonNull Context context) {
        this.appContext = context.getApplicationContext();
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.mediaSessionManager = (MediaSessionManager) appContext.getSystemService(Context.MEDIA_SESSION_SERVICE);
        this.audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        this.preferences = new TimerPreferences(appContext);
        this.listenerComponent = MediaAccessHelper.getNotificationListenerComponentName(appContext);
    }

    public void setListener(MediaControlListener listener) {
        this.listener = listener;
    }

    /**
     * Checks if notification access is granted and informs listener.
     */
    public boolean checkPermission() {
        boolean granted = MediaAccessHelper.isNotificationListenerAccessGranted(appContext);
        if (listener != null) {
            listener.onPermissionStatusChanged(granted);
        }
        return granted;
    }

    /**
     * Registers system listener for active media session changes.
     */
    public synchronized void registerSessionListener() {
        if (isListenerRegistered) {
            return;
        }

        if (!MediaAccessHelper.isNotificationListenerAccessGranted(appContext)) {
            Log.d(TAG, "Notification listener access not granted. Skipping session listener registration.");
            return;
        }

        try {
            if (mediaSessionManager != null) {
                mediaSessionManager.addOnActiveSessionsChangedListener(activeSessionsListener, listenerComponent);
                isListenerRegistered = true;
                Log.d(TAG, "Active sessions changed listener registered.");
            }
        } catch (SecurityException e) {
            Log.w(TAG, "SecurityException registering active sessions listener: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Error registering active sessions listener: " + e.getMessage());
        }
    }

    /**
     * Unregisters the session listener to prevent memory leaks and duplicate callbacks.
     */
    public synchronized void unregisterSessionListener() {
        if (!isListenerRegistered) {
            return;
        }

        try {
            if (mediaSessionManager != null) {
                mediaSessionManager.removeOnActiveSessionsChangedListener(activeSessionsListener);
            }
        } catch (Exception e) {
            Log.w(TAG, "Error unregistering active sessions listener: " + e.getMessage());
        } finally {
            isListenerRegistered = false;
        }
    }

    /**
     * Queries active media sessions and AudioManager playback status, returning the primary candidate.
     */
    @Nullable
    public MediaSessionInfo refreshActiveSessions() {
        boolean granted = checkPermission();
        List<MediaController> controllers = granted ? getActiveControllers() : Collections.emptyList();
        MediaSessionInfo primary = buildPrimaryOrAudioSessionInfo(controllers);

        if (listener != null) {
            listener.onSessionDetected(primary);
            if (primary != null) {
                listener.onControlResult(MediaControlResult.sessionDetected(primary.getAppName()));
            } else if (!granted) {
                listener.onControlResult(MediaControlResult.accessRequired());
            } else {
                listener.onControlResult(MediaControlResult.noSessionFound());
            }
        }

        return primary;
    }

    /**
     * Manual stop/pause test method with callback. Shares the 4-tier universal stop pipeline
     * with timer expiry auto-stop.
     */
    public void pauseActiveMedia(@Nullable OnCompletionMediaPauseListener callback) {
        performPauseWithVerification(false, callback != null ? callback : result -> {
            // Completed
        });
    }

    /**
     * Backward-compatible overload for manual pause testing.
     */
    @NonNull
    public MediaControlResult pauseActiveMedia() {
        pauseActiveMedia((OnCompletionMediaPauseListener) null);
        return MediaControlResult.noSessionFound();
    }

    /**
     * Automatic universal media stop at timer completion.
     */
    public void pauseAtTimerCompletion(@NonNull OnCompletionMediaPauseListener callback) {
        performPauseWithVerification(true, callback);
    }

    /**
     * Cancels any in-flight escalation steps, silent AudioTrack, or audio focus requests.
     */
    public void cancelPendingOperations() {
        activeRunId.incrementAndGet();
        mainHandler.removeCallbacksAndMessages(null);
        stopAndReleaseSilentTrack();
        abandonActiveAudioFocus();
    }

    /**
     * Core 4-tier universal media stopping pipeline shared by manual testing and timer completion.
     */
    private void performPauseWithVerification(
            boolean isTimerCompletion,
            @NonNull OnCompletionMediaPauseListener callback
    ) {
        cancelPendingOperations();
        final long runId = activeRunId.get();

        // Safety check: do not steal audio focus or mute while on a phone/VoIP call
        if (isActivePhoneCall()) {
            MediaControlResult callResult = isTimerCompletion
                    ? MediaControlResult.timerCompletedCallActive()
                    : MediaControlResult.skippedActiveCall();
            emitFinalResult(runId, callResult, callback);
            return;
        }

        boolean hasAccess = checkPermission();
        List<MediaController> controllers = hasAccess ? getActiveControllers() : Collections.emptyList();
        List<MediaController> playingControllers = selectPlayingControllers(controllers);
        boolean isMusicActive = isAudioManagerMusicActive();

        if (playingControllers.isEmpty() && !isMusicActive) {
            if (canExitForegroundVideoToHome(isTimerCompletion)) {
                Log.i(TAG, "No active audio/session detected, but screen is unlocked in external app with Home-exit enabled. Exiting foreground app.");
                executeExitToHomeTier(runId, playingControllers, null, isTimerCompletion, callback);
                return;
            }
            MediaControlResult emptyResult;
            if (!hasAccess) {
                emptyResult = isTimerCompletion
                        ? MediaControlResult.timerCompletedAccessMissing()
                        : MediaControlResult.accessRequired();
            } else {
                emptyResult = isTimerCompletion
                        ? MediaControlResult.timerCompletedNoSession()
                        : MediaControlResult.noSessionFound();
            }
            emitFinalResult(runId, emptyResult, callback);
            return;
        }

        String detectedAppName = resolvePrimaryPlayingAppName(playingControllers, controllers);

        if (listener != null && !isTimerCompletion) {
            listener.onControlResult(MediaControlResult.stoppingInProgress(detectedAppName));
        }

        Log.i(TAG, String.format(
                "[%s] Starting universal stop pipeline: hasAccess=%b, playingSessions=%d, isMusicActive=%b, primaryApp='%s'",
                isTimerCompletion ? "TimerExpiry" : "ManualStop",
                hasAccess, playingControllers.size(), isMusicActive, detectedAppName
        ));

        if (hasAccess && !playingControllers.isEmpty()) {
            executeTier1MediaSessions(runId, playingControllers, detectedAppName, isTimerCompletion, callback);
        } else {
            // No MediaSession playing (e.g., Bhagavad Gita / WebView / missing listener access) -> escalate directly
            executeTier2MediaKeyDispatch(runId, playingControllers, detectedAppName, isTimerCompletion, callback);
        }
    }

    /**
     * Tier 1: Dispatch pause/stop/media-key to ALL active playing MediaControllers,
     * even if PlaybackState omits ACTION_PAUSE, then verify both session state and AudioManager.
     */
    private void executeTier1MediaSessions(
            final long runId,
            @NonNull final List<MediaController> playingControllers,
            @Nullable final String detectedAppName,
            final boolean isTimerCompletion,
            @NonNull final OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) return;

        final List<MediaController.Callback> registeredCallbacks = new ArrayList<>();
        final AtomicBoolean tierResolved = new AtomicBoolean(false);
        final Runnable[] timeoutHolder = new Runnable[1];

        for (MediaController controller : playingControllers) {
            if (controller == null) continue;
            String pkg = controller.getPackageName();
            String appName = resolveAppName(pkg);
            logSessionDetails("Tier1-MediaSession", controller);

            PlaybackState state = safeGetPlaybackState(controller);
            long actions = state != null ? state.getActions() : 0L;
            boolean hasPause = (actions & PlaybackState.ACTION_PAUSE) != 0;
            boolean hasPlayPause = (actions & PlaybackState.ACTION_PLAY_PAUSE) != 0;
            boolean hasStop = (actions & PlaybackState.ACTION_STOP) != 0;

            try {
                MediaController.TransportControls controls = controller.getTransportControls();
                if (controls != null) {
                    if (hasPause || hasPlayPause || !hasStop) {
                        controls.pause();
                        Log.i(TAG, "Tier 1: dispatched controls.pause() to " + appName);
                    } else {
                        controls.stop();
                        Log.i(TAG, "Tier 1: dispatched controls.stop() to " + appName);
                    }
                }
                // For sessions that omit pause capabilities (like Prime Video), also send a targeted media pause key event
                if (!supportsPauseAction(actions) || controls == null) {
                    dispatchControllerMediaKey(controller, KeyEvent.KEYCODE_MEDIA_PAUSE);
                }
            } catch (Exception e) {
                Log.w(TAG, "Tier 1: error controlling session for " + appName + ": " + e.getMessage());
            }

            MediaController.Callback controllerCallback = new MediaController.Callback() {
                @Override
                public void onPlaybackStateChanged(@Nullable PlaybackState newState) {
                    if (runId != activeRunId.get() || tierResolved.get()) return;
                    if (newState != null && isPausedOrStopped(newState.getState())) {
                        if (!isAnyMediaStillActive(playingControllers)) {
                            if (tierResolved.compareAndSet(false, true)) {
                                mainHandler.removeCallbacks(timeoutHolder[0]);
                                unregisterCallbacks(playingControllers, registeredCallbacks);
                                String label = detectedAppName != null ? detectedAppName : appName;
                                Log.i(TAG, "Tier 1 succeeded via Callback for " + label);
                                MediaControlResult result = isTimerCompletion
                                        ? MediaControlResult.timerCompletedPlaybackPaused(label)
                                        : MediaControlResult.pauseConfirmed(label);
                                emitFinalResult(runId, result, callback);
                            }
                        }
                    }
                }
            };
            registeredCallbacks.add(controllerCallback);
            try {
                controller.registerCallback(controllerCallback, mainHandler);
            } catch (Exception e) {
                Log.w(TAG, "Could not register callback for " + appName + ": " + e.getMessage());
            }
        }

        timeoutHolder[0] = () -> {
            if (runId != activeRunId.get()) {
                unregisterCallbacks(playingControllers, registeredCallbacks);
                return;
            }
            if (!tierResolved.compareAndSet(false, true)) {
                return;
            }
            unregisterCallbacks(playingControllers, registeredCallbacks);

            if (!isAnyMediaStillActive(playingControllers)) {
                String label = detectedAppName != null ? detectedAppName : SYNTHETIC_AUDIO_APP_NAME;
                Log.i(TAG, "Tier 1 confirmed stopped on timeout check for " + label);
                MediaControlResult result = isTimerCompletion
                        ? MediaControlResult.timerCompletedPlaybackPaused(label)
                        : MediaControlResult.pauseConfirmed(label);
                emitFinalResult(runId, result, callback);
            } else {
                Log.i(TAG, "Tier 1 did not halt all active media. Escalating to Tier 2 (Media Keys).");
                executeTier2MediaKeyDispatch(runId, playingControllers, detectedAppName, isTimerCompletion, callback);
            }
        };

        mainHandler.postDelayed(timeoutHolder[0], TIER1_SESSION_TIMEOUT_MS);
    }

    /**
     * Tier 2: Dispatch system-wide KEYCODE_MEDIA_PAUSE (and KEYCODE_MEDIA_STOP) through AudioManager.
     */
    private void executeTier2MediaKeyDispatch(
            final long runId,
            @NonNull final List<MediaController> playingControllers,
            @Nullable final String detectedAppName,
            final boolean isTimerCompletion,
            @NonNull final OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) return;

        dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        Log.i(TAG, "Tier 2: dispatched system KEYCODE_MEDIA_PAUSE");

        mainHandler.postDelayed(() -> {
            if (runId != activeRunId.get()) return;
            if (!isAnyMediaStillActive(playingControllers)) {
                String label = detectedAppName != null ? detectedAppName : SYNTHETIC_AUDIO_APP_NAME;
                Log.i(TAG, "Tier 2 (MEDIA_PAUSE) stopped active media for " + label);
                MediaControlResult result = isTimerCompletion
                        ? MediaControlResult.timerCompletedPlaybackPaused(label)
                        : MediaControlResult.pauseConfirmed(label);
                emitFinalResult(runId, result, callback);
                return;
            }

            dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_STOP);
            Log.i(TAG, "Tier 2: dispatched system KEYCODE_MEDIA_STOP");

            mainHandler.postDelayed(() -> {
                if (runId != activeRunId.get()) return;
                if (!isAnyMediaStillActive(playingControllers)) {
                    String label = detectedAppName != null ? detectedAppName : SYNTHETIC_AUDIO_APP_NAME;
                    Log.i(TAG, "Tier 2 (MEDIA_STOP) stopped active media for " + label);
                    MediaControlResult result = isTimerCompletion
                            ? MediaControlResult.timerCompletedPlaybackPaused(label)
                            : MediaControlResult.pauseConfirmed(label);
                    emitFinalResult(runId, result, callback);
                } else {
                    Log.i(TAG, "Tier 2 did not halt active media. Escalating to Tier 3 (Audio Focus).");
                    executeTier3AudioFocusTakeover(runId, playingControllers, detectedAppName, isTimerCompletion, callback);
                }
            }, TIER2_VERIFY_TIMEOUT_MS);

        }, TIER2_KEY_STOP_DELAY_MS);
    }

    /**
     * Tier 3: Request permanent AUDIOFOCUS_GAIN while playing a brief 300ms silent AudioTrack
     * buffer so Android sends AUDIOFOCUS_LOSS to Prime Video, Amazon apps, browsers, and
     * focus-aware devotional apps even when the phone is locked.
     */
    private void executeTier3AudioFocusTakeover(
            final long runId,
            @NonNull final List<MediaController> playingControllers,
            @Nullable final String detectedAppName,
            final boolean isTimerCompletion,
            @NonNull final OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) return;

        if (audioManager == null) {
            executeTier4VolumeMuteFallback(runId, detectedAppName, isTimerCompletion, callback);
            return;
        }

        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();

            AudioFocusRequest focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(focusChange -> {
                        // Intentional no-op
                    }, mainHandler)
                    .build();

            activeFocusRequest.set(focusRequest);
            int focusResult = audioManager.requestAudioFocus(focusRequest);
            Log.i(TAG, "Tier 3: requestAudioFocus(AUDIOFOCUS_GAIN) returned " + focusResult);
        } catch (Throwable t) {
            Log.w(TAG, "Tier 3: error requesting audio focus: " + t.getMessage());
        }

        // Play a 300ms silent PCM zero-buffer to enforce focus takeover on Android 12-16
        playBriefSilentAudioTrack(runId);

        mainHandler.postDelayed(() -> {
            if (runId != activeRunId.get()) {
                abandonActiveAudioFocus();
                return;
            }

            stopAndReleaseSilentTrack();
            boolean stillActive = isAnyMediaStillActive(playingControllers);
            abandonActiveAudioFocus();

            boolean shouldExitToHome = canExitForegroundVideoToHome(isTimerCompletion)
                    && (stillActive || playingControllers.isEmpty());

            if (shouldExitToHome) {
                Log.i(TAG, "Tier 3 finished (stillActive=" + stillActive + "); returning to Home screen to stop foreground video playback.");
                executeExitToHomeTier(runId, playingControllers, detectedAppName, isTimerCompletion, callback);
            } else if (!stillActive) {
                Log.i(TAG, "Tier 3 (Audio Focus takeover) stopped active media for " + detectedAppName);
                MediaControlResult result = isTimerCompletion
                        ? MediaControlResult.timerCompletedStoppedUniversal(detectedAppName)
                        : MediaControlResult.stoppedViaAudioFocus(detectedAppName);
                emitFinalResult(runId, result, callback);
            } else {
                Log.i(TAG, "Tier 3 did not halt active media. Escalating to Tier 4 (Volume Mute Fallback).");
                executeTier4VolumeMuteFallback(runId, detectedAppName, isTimerCompletion, callback);
            }
        }, TIER3_FOCUS_VERIFY_DELAY_MS);
    }

    private boolean canExitForegroundVideoToHome(boolean isTimerCompletion) {
        return isTimerCompletion
                && !isAppUiForeground
                && preferences.isGoHomeOnExpiryEnabled()
                && MediaAccessHelper.canDrawOverlays(appContext)
                && MediaAccessHelper.isScreenInteractiveAndUnlocked(appContext);
    }

    /**
     * Exits foreground video apps (e.g., Instagram Reels, Shorts) to the Android Home screen
     * when the screen is unlocked and Display-over-other-apps permission is granted.
     */
    private void executeExitToHomeTier(
            final long runId,
            @NonNull final List<MediaController> playingControllers,
            @Nullable final String detectedAppName,
            final boolean isTimerCompletion,
            @NonNull final OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) return;

        boolean launchedHome = false;
        try {
            Intent homeIntent = new Intent(Intent.ACTION_MAIN);
            homeIntent.addCategory(Intent.CATEGORY_HOME);
            homeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(homeIntent);
            launchedHome = true;
            Log.i(TAG, "Home-exit tier: launched Android Home screen to stop foreground video.");
        } catch (Throwable t) {
            Log.w(TAG, "Home-exit tier: could not launch Home screen: " + t.getMessage());
        }

        if (!launchedHome) {
            if (isAnyMediaStillActive(playingControllers)) {
                executeTier4VolumeMuteFallback(runId, detectedAppName, isTimerCompletion, callback);
            } else {
                MediaControlResult result = isTimerCompletion
                        ? MediaControlResult.timerCompletedStoppedUniversal(detectedAppName)
                        : MediaControlResult.stoppedViaAudioFocus(detectedAppName);
                emitFinalResult(runId, result, callback);
            }
            return;
        }

        mainHandler.postDelayed(() -> {
            if (runId != activeRunId.get()) return;
            if (!isAnyMediaStillActive(playingControllers)) {
                emitFinalResult(runId, MediaControlResult.timerCompletedExitedToHome(), callback);
            } else {
                Log.i(TAG, "Audio still active after exiting to Home; escalating to Tier 4 (Volume Mute Fallback).");
                executeTier4VolumeMuteFallback(runId, detectedAppName, isTimerCompletion, callback);
            }
        }, TIER_HOME_VERIFY_DELAY_MS);
    }

    /**
     * Tier 4: For apps that ignore MediaSession, Media Keys, and AudioFocus
     * (e.g., raw MediaPlayer Bhagavad Gita apps or embedded WebViews), smoothly fade and mute
     * STREAM_MUSIC and save the previous volume for one-tap restore.
     */
    private void executeTier4VolumeMuteFallback(
            final long runId,
            @Nullable final String detectedAppName,
            final boolean isTimerCompletion,
            @NonNull final OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) return;

        boolean autoMuteEnabled = preferences.isAutoMuteFallbackEnabled();
        boolean isVolumeFixed = isAudioVolumeFixed();

        if (!autoMuteEnabled || isVolumeFixed || audioManager == null) {
            Log.w(TAG, String.format("Tier 4 skipped (autoMuteEnabled=%b, isVolumeFixed=%b)", autoMuteEnabled, isVolumeFixed));
            MediaControlResult unconfirmed;
            if (detectedAppName != null && !detectedAppName.isEmpty()) {
                unconfirmed = isTimerCompletion
                        ? MediaControlResult.timerCompletedPauseUnconfirmed(detectedAppName)
                        : MediaControlResult.pauseUnconfirmed(detectedAppName);
            } else {
                unconfirmed = isTimerCompletion
                        ? MediaControlResult.timerCompletedPauseFailed(null)
                        : MediaControlResult.unableToControl(null);
            }
            emitFinalResult(runId, unconfirmed, callback);
            return;
        }

        int currentVolume = 0;
        int maxVolume = 15;
        try {
            currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            maxVolume = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        } catch (Throwable t) {
            Log.w(TAG, "Tier 4: error reading STREAM_MUSIC volume: " + t.getMessage());
        }

        final int savedPercent;
        if (currentVolume > 0) {
            preferences.savePendingRestoreVolume(currentVolume, maxVolume);
            savedPercent = MediaStopPlanner.toVolumePercent(currentVolume, maxVolume);
        } else if (preferences.hasPendingVolumeRestore()) {
            savedPercent = MediaStopPlanner.toVolumePercent(
                    preferences.getPendingRestoreVolume(),
                    preferences.getPendingRestoreMaxVolume()
            );
        } else {
            savedPercent = 0;
        }

        List<Integer> fadeLevels = MediaStopPlanner.computeVolumeFadeSteps(currentVolume, TIER4_FADE_STEPS);
        if (fadeLevels.isEmpty()) {
            safeSetMusicVolume(0);
            MediaControlResult muted = isTimerCompletion
                    ? MediaControlResult.timerCompletedMutedFallback(detectedAppName, savedPercent)
                    : MediaControlResult.mutedFallback(detectedAppName, savedPercent);
            emitFinalResult(runId, muted, callback);
            return;
        }

        Log.i(TAG, "Tier 4: fading STREAM_MUSIC from " + currentVolume + " across " + fadeLevels.size() + " steps.");
        applyFadeStep(runId, fadeLevels, 0, detectedAppName, savedPercent, isTimerCompletion, callback);
    }

    private void applyFadeStep(
            final long runId,
            @NonNull final List<Integer> fadeLevels,
            final int index,
            @Nullable final String detectedAppName,
            final int savedPercent,
            final boolean isTimerCompletion,
            @NonNull final OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) return;

        int level = fadeLevels.get(index);
        safeSetMusicVolume(level);

        if (index + 1 < fadeLevels.size()) {
            mainHandler.postDelayed(
                    () -> applyFadeStep(runId, fadeLevels, index + 1, detectedAppName, savedPercent, isTimerCompletion, callback),
                    TIER4_FADE_STEP_DELAY_MS
            );
        } else {
            Log.i(TAG, "Tier 4: STREAM_MUSIC muted cleanly. Saved previous level=" + savedPercent + "%");
            MediaControlResult muted = isTimerCompletion
                    ? MediaControlResult.timerCompletedMutedFallback(detectedAppName, savedPercent)
                    : MediaControlResult.mutedFallback(detectedAppName, savedPercent);
            emitFinalResult(runId, muted, callback);
        }
    }

    /**
     * Restores the media volume saved by Tier 4 mute fallback and clears the pending restore flag.
     *
     * @return restored percentage [1..100], or -1 if no pending restore volume exists.
     */
    public static int restoreMutedVolume(@NonNull Context context) {
        Context appCtx = context.getApplicationContext();
        TimerPreferences prefs = new TimerPreferences(appCtx);
        int savedVolume = prefs.getPendingRestoreVolume();
        if (savedVolume <= 0) {
            prefs.clearPendingRestoreVolume();
            return -1;
        }

        AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            try {
                int maxVol = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                int clamped = MediaStopPlanner.clampVolume(savedVolume, maxVol);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
                int pct = MediaStopPlanner.toVolumePercent(clamped, maxVol);
                prefs.clearPendingRestoreVolume();
                Log.i(TAG, "Restored STREAM_MUSIC volume to " + clamped + "/" + maxVol + " (" + pct + "%)");
                return pct;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to restore STREAM_MUSIC volume: " + t.getMessage());
            }
        }
        prefs.clearPendingRestoreVolume();
        return -1;
    }

    private void emitFinalResult(
            long runId,
            @NonNull MediaControlResult result,
            @NonNull OnCompletionMediaPauseListener callback
    ) {
        if (runId != activeRunId.get()) {
            return;
        }
        if (listener != null) {
            listener.onControlResult(result);
        }
        callback.onCompletionResult(result);
    }

    private void playBriefSilentAudioTrack(final long runId) {
        Thread trackThread = new Thread(() -> {
            AudioTrack track = null;
            try {
                int sampleRate = 16000;
                int minBuf = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                );
                int bufSize = Math.max(minBuf, sampleRate * 2 / 4);
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setBufferSizeInBytes(bufSize)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();

                byte[] silence = new byte[bufSize];
                track.write(silence, 0, silence.length);
                activeSilentTrack.set(track);
                if (runId != activeRunId.get()) {
                    return;
                }
                track.play();
                Thread.sleep(TIER3_SILENT_TRACK_DURATION_MS);
            } catch (Throwable t) {
                Log.d(TAG, "Silent AudioTrack helper ended/skipped: " + t.getMessage());
            } finally {
                if (track != null) {
                    activeSilentTrack.compareAndSet(track, null);
                    try {
                        if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                            track.stop();
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        track.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "SilentAudioFocusHelper");
        trackThread.setDaemon(true);
        trackThread.start();
    }

    private void stopAndReleaseSilentTrack() {
        AudioTrack track = activeSilentTrack.getAndSet(null);
        if (track != null) {
            try {
                if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                track.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void abandonActiveAudioFocus() {
        AudioFocusRequest req = activeFocusRequest.getAndSet(null);
        if (req != null && audioManager != null) {
            try {
                audioManager.abandonAudioFocusRequest(req);
            } catch (Throwable ignored) {
            }
        }
    }

    private void dispatchControllerMediaKey(@NonNull MediaController controller, int keyCode) {
        try {
            long eventTime = SystemClock.uptimeMillis();
            controller.dispatchMediaButtonEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0));
            controller.dispatchMediaButtonEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0));
            Log.i(TAG, "Dispatched controller media KeyEvent " + keyCode + " to " + controller.getPackageName());
        } catch (Exception e) {
            Log.w(TAG, "Failed dispatching controller media key to " + controller.getPackageName() + ": " + e.getMessage());
        }
    }

    private void dispatchSystemMediaKey(int keyCode) {
        if (audioManager == null) return;
        try {
            long eventTime = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0));
        } catch (Exception e) {
            Log.w(TAG, "Failed dispatching system media key " + keyCode + ": " + e.getMessage());
        }
    }

    private void safeSetMusicVolume(int index) {
        if (audioManager == null) return;
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to set STREAM_MUSIC volume to " + index + ": " + t.getMessage());
        }
    }

    private boolean isAudioVolumeFixed() {
        if (audioManager == null) return false;
        try {
            return audioManager.isVolumeFixed();
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isActivePhoneCall() {
        if (audioManager == null) return false;
        try {
            return MediaStopPlanner.isPhoneCallActive(audioManager.getMode());
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isAudioManagerMusicActive() {
        if (audioManager == null) return false;
        try {
            return audioManager.isMusicActive();
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isAnyMediaStillActive(@NonNull List<MediaController> targetedControllers) {
        if (isAudioManagerMusicActive()) {
            return true;
        }
        // Check targeted controllers as well as freshly queried sessions
        for (MediaController controller : targetedControllers) {
            if (controller == null) continue;
            PlaybackState state = safeGetPlaybackState(controller);
            if (state != null && isPlayingState(state.getState())) {
                return true;
            }
        }
        if (MediaAccessHelper.isNotificationListenerAccessGranted(appContext)) {
            for (MediaController controller : getActiveControllers()) {
                if (controller == null) continue;
                PlaybackState state = safeGetPlaybackState(controller);
                if (state != null && isPlayingState(state.getState())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void unregisterCallbacks(
            @NonNull List<MediaController> controllers,
            @NonNull List<MediaController.Callback> callbacks
    ) {
        int count = Math.min(controllers.size(), callbacks.size());
        for (int i = 0; i < count; i++) {
            MediaController controller = controllers.get(i);
            MediaController.Callback cb = callbacks.get(i);
            if (controller != null && cb != null) {
                safelyUnregisterCallback(controller, cb);
            }
        }
    }

    private void safelyUnregisterCallback(@NonNull MediaController controller, @NonNull MediaController.Callback callback) {
        try {
            controller.unregisterCallback(callback);
        } catch (Exception ignored) {
        }
    }

    @Nullable
    private PlaybackState safeGetPlaybackState(@NonNull MediaController controller) {
        try {
            return controller.getPlaybackState();
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    private List<MediaController> getActiveControllers() {
        List<MediaController> controllers = new ArrayList<>();
        if (mediaSessionManager == null) {
            return controllers;
        }

        try {
            List<MediaController> result = mediaSessionManager.getActiveSessions(listenerComponent);
            if (result != null) {
                controllers.addAll(result);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "SecurityException retrieving active media sessions: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Error retrieving active media sessions: " + e.getMessage());
        }
        return controllers;
    }

    /**
     * Collects ALL controllers currently in a playing/buffering/connecting state so multiple
     * simultaneous sessions (e.g., muted background video + audio player) are all stopped.
     */
    @NonNull
    public List<MediaController> selectPlayingControllers(@NonNull List<MediaController> controllers) {
        List<MediaController> playing = new ArrayList<>();
        for (MediaController controller : controllers) {
            if (controller == null) continue;
            PlaybackState state = safeGetPlaybackState(controller);
            if (state != null && isPlayingState(state.getState())) {
                playing.add(controller);
            }
        }
        return playing;
    }

    /**
     * Selection Strategy when inspecting or choosing a primary controller:
     * 1. Prioritize a session that is actively PLAYING and explicitly supports ACTION_PAUSE / ACTION_PLAY_PAUSE / ACTION_STOP.
     * 2. If no playing session supports pause, check if any playing session exists.
     * 3. If no session is playing, check for a non-playing session that supports pause.
     * 4. Otherwise, fallback to the first controller in the list.
     */
    @Nullable
    public MediaController selectTargetController(@NonNull List<MediaController> controllers) {
        MediaController playingWithPause = null;
        MediaController playingWithoutPause = null;
        MediaController nonPlayingWithPause = null;

        for (MediaController controller : controllers) {
            if (controller == null) continue;
            try {
                PlaybackState state = controller.getPlaybackState();
                int stateCode = state != null ? state.getState() : PlaybackState.STATE_NONE;
                long actions = state != null ? state.getActions() : 0L;

                boolean playing = isPlayingState(stateCode);
                boolean canPause = supportsPauseAction(actions);

                if (playing && canPause) {
                    playingWithPause = controller;
                    break;
                } else if (playing && playingWithoutPause == null) {
                    playingWithoutPause = controller;
                } else if (canPause && nonPlayingWithPause == null) {
                    nonPlayingWithPause = controller;
                }
            } catch (Exception e) {
                Log.w(TAG, "Transient error inspecting controller: " + e.getMessage());
            }
        }

        if (playingWithPause != null) return playingWithPause;
        if (playingWithoutPause != null) return playingWithoutPause;
        if (nonPlayingWithPause != null) return nonPlayingWithPause;
        return controllers.isEmpty() ? null : controllers.get(0);
    }

    @Nullable
    private String resolvePrimaryPlayingAppName(
            @NonNull List<MediaController> playingControllers,
            @NonNull List<MediaController> allControllers
    ) {
        if (!playingControllers.isEmpty()) {
            MediaController primary = selectTargetController(playingControllers);
            if (primary != null) {
                return resolveAppName(primary.getPackageName());
            }
        }
        // If no MediaSession is playing, audio is coming from a non-session app (do not falsely blame a paused session like Spotify)
        if (isAudioManagerMusicActive()) {
            return null;
        }
        if (!allControllers.isEmpty()) {
            MediaController first = selectTargetController(allControllers);
            if (first != null) {
                return resolveAppName(first.getPackageName());
            }
        }
        return null;
    }

    @Nullable
    private MediaSessionInfo buildPrimaryOrAudioSessionInfo(@Nullable List<MediaController> controllers) {
        List<MediaController> safeList = controllers != null ? controllers : Collections.emptyList();
        MediaSessionInfo primary = findPrimarySession(safeList);
        boolean isMusicActive = isAudioManagerMusicActive();

        // If a playing session exists, return it directly
        if (primary != null && primary.isPlaying()) {
            return primary;
        }

        // If no MediaSession is actively playing but audio hardware is active (e.g., Bhagavad Gita / WebView / Amazon video),
        // surface an active audio session so the main view knows running media is ready to stop.
        if (isMusicActive) {
            return new MediaSessionInfo(
                    SYNTHETIC_AUDIO_PACKAGE,
                    SYNTHETIC_AUDIO_APP_NAME,
                    true,
                    true,
                    0L,
                    "Non-session audio (universal stop ready)",
                    null,
                    "Playing"
            );
        }

        return primary;
    }

    @Nullable
    private MediaSessionInfo findPrimarySession(@Nullable List<MediaController> controllers) {
        if (controllers == null || controllers.isEmpty()) {
            return null;
        }

        MediaController target = selectTargetController(controllers);
        if (target == null) {
            return null;
        }

        String packageName = target.getPackageName();
        String appName = resolveAppName(packageName);
        logSessionDetails("InspectSession", target);

        PlaybackState state = safeGetPlaybackState(target);

        boolean isPlaying = false;
        boolean canPause = false;
        long actions = 0L;
        String stateText = "Idle";

        if (state != null) {
            int playbackStateInt = state.getState();
            isPlaying = isPlayingState(playbackStateInt);
            actions = state.getActions();
            canPause = supportsPauseAction(actions);
            stateText = formatStateCode(playbackStateInt).replace("STATE_", "");
            if (!stateText.isEmpty()) {
                stateText = stateText.substring(0, 1).toUpperCase() + stateText.substring(1).toLowerCase();
            }
        }

        MediaMetadata metadata = null;
        try {
            metadata = target.getMetadata();
        } catch (Exception e) {
            Log.w(TAG, "Could not retrieve metadata for " + appName + ": " + e.getMessage());
        }

        String trackTitle = null;
        String artist = null;

        if (metadata != null) {
            try {
                trackTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE);
                artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
                if (artist == null) {
                    artist = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                }
            } catch (Exception ignored) {
            }
        }

        return new MediaSessionInfo(packageName, appName, isPlaying, canPause, actions, trackTitle, artist, stateText);
    }

    /**
     * Logs the selected session's package name, playback state, supported action flags,
     * and explicit capabilities for diagnostic traceability.
     */
    public void logSessionDetails(@NonNull String contextTag, @NonNull MediaController controller) {
        String pkg = controller.getPackageName();
        String appName = resolveAppName(pkg);
        PlaybackState state = safeGetPlaybackState(controller);

        if (state != null) {
            long actions = state.getActions();
            boolean hasPause = (actions & PlaybackState.ACTION_PAUSE) != 0;
            boolean hasPlayPause = (actions & PlaybackState.ACTION_PLAY_PAUSE) != 0;
            boolean hasStop = (actions & PlaybackState.ACTION_STOP) != 0;
            int stateCode = state.getState();
            String stateStr = formatStateCode(stateCode);
            Log.i(TAG, String.format(
                    "[%s] Target Session: App='%s', Pkg='%s', State=%s(%d), Actions=0x%x (ACTION_PAUSE=%b, ACTION_PLAY_PAUSE=%b, ACTION_STOP=%b)",
                    contextTag, appName, pkg, stateStr, stateCode, actions, hasPause, hasPlayPause, hasStop
            ));
        } else {
            Log.i(TAG, String.format("[%s] Target Session: App='%s', Pkg='%s' has null PlaybackState", contextTag, appName, pkg));
        }
    }

    @NonNull
    public String resolveAppName(@NonNull String packageName) {
        if (SYNTHETIC_AUDIO_PACKAGE.equals(packageName)) return SYNTHETIC_AUDIO_APP_NAME;
        if ("com.spotify.music".equalsIgnoreCase(packageName)) return "Spotify";
        if ("com.google.android.youtube".equalsIgnoreCase(packageName)) return "YouTube";
        if ("com.google.android.apps.youtube.music".equalsIgnoreCase(packageName)) return "YouTube Music";
        if ("com.amazon.mp3".equalsIgnoreCase(packageName)) return "Amazon Music";
        if ("com.amazon.avod.thirdpartyclient".equalsIgnoreCase(packageName)
                || "com.amazon.amazonvideo.livingroom".equalsIgnoreCase(packageName)
                || "com.amazon.primevideo.anywhere".equalsIgnoreCase(packageName)) {
            return "Prime Video";
        }
        if ("com.amazon.minitv.android.app".equalsIgnoreCase(packageName)) return "Amazon miniTV";
        if ("com.audible.application".equalsIgnoreCase(packageName)) return "Audible";
        if ("com.amazon.kindle".equalsIgnoreCase(packageName)) return "Kindle";
        if ("in.amazon.mShop.android.shopping".equalsIgnoreCase(packageName)
                || "com.amazon.mShop.android.shopping".equalsIgnoreCase(packageName)) {
            return "Amazon Shopping";
        }
        if ("com.apple.android.music".equalsIgnoreCase(packageName)) return "Apple Music";
        if ("com.soundcloud.android".equalsIgnoreCase(packageName)) return "SoundCloud";
        if ("com.netflix.mediaclient".equalsIgnoreCase(packageName)) return "Netflix";
        if ("in.startv.hotstar".equalsIgnoreCase(packageName)) return "JioHotstar";
        if ("com.jio.media.jiobeats".equalsIgnoreCase(packageName)) return "JioSaavn";
        if ("com.gaana".equalsIgnoreCase(packageName)) return "Gaana";
        if ("com.bsbportal.music".equalsIgnoreCase(packageName)) return "Wynk Music";
        if ("com.android.chrome".equalsIgnoreCase(packageName)) return "Chrome";
        if ("com.instagram.android".equalsIgnoreCase(packageName)) return "Instagram";

        try {
            PackageManager pm = appContext.getPackageManager();
            ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0);
            CharSequence label = pm.getApplicationLabel(appInfo);
            if (label != null) {
                return label.toString();
            }
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return packageName;
    }

    public static boolean supportsPauseAction(long actions) {
        return (actions & (PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)) != 0;
    }

    public static boolean isPlayingState(int stateCode) {
        return stateCode == PlaybackState.STATE_PLAYING
                || stateCode == PlaybackState.STATE_BUFFERING
                || stateCode == PlaybackState.STATE_CONNECTING;
    }

    public static boolean isPausedOrStopped(int stateCode) {
        return stateCode == PlaybackState.STATE_PAUSED
                || stateCode == PlaybackState.STATE_STOPPED
                || stateCode == PlaybackState.STATE_NONE;
    }

    public static String formatStateCode(int stateCode) {
        switch (stateCode) {
            case PlaybackState.STATE_PLAYING: return "STATE_PLAYING";
            case PlaybackState.STATE_PAUSED: return "STATE_PAUSED";
            case PlaybackState.STATE_STOPPED: return "STATE_STOPPED";
            case PlaybackState.STATE_BUFFERING: return "STATE_BUFFERING";
            case PlaybackState.STATE_CONNECTING: return "STATE_CONNECTING";
            case PlaybackState.STATE_FAST_FORWARDING: return "STATE_FAST_FORWARDING";
            case PlaybackState.STATE_REWINDING: return "STATE_REWINDING";
            case PlaybackState.STATE_SKIPPING_TO_NEXT: return "STATE_SKIPPING_TO_NEXT";
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS: return "STATE_SKIPPING_TO_PREVIOUS";
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM: return "STATE_SKIPPING_TO_QUEUE_ITEM";
            case PlaybackState.STATE_ERROR: return "STATE_ERROR";
            case PlaybackState.STATE_NONE: return "STATE_NONE";
            default: return "STATE_UNKNOWN(" + stateCode + ")";
        }
    }

    public void cleanup() {
        cancelPendingOperations();
        unregisterSessionListener();
        listener = null;
    }
}
