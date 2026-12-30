package com.smartsleeptimer.app.viewmodel;

import android.app.Application;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.smartsleeptimer.app.media.MediaControlManager;
import com.smartsleeptimer.app.media.MediaControlResult;
import com.smartsleeptimer.app.media.MediaSessionInfo;
import com.smartsleeptimer.app.media.MediaStopPlanner;
import com.smartsleeptimer.app.service.SleepTimerService;
import com.smartsleeptimer.app.util.TimerPreferences;

/**
 * ViewModel managing universal media playback control state, session inspection,
 * auto-mute fallback preference, and muted volume restoration.
 */
public class MediaControlViewModel extends AndroidViewModel implements MediaControlManager.MediaControlListener {

    private final MediaControlManager mediaControlManager;
    private final TimerPreferences preferences;

    private final MutableLiveData<Boolean> isPermissionGrantedLiveData = new MutableLiveData<>();
    private final MutableLiveData<MediaSessionInfo> detectedSessionLiveData = new MutableLiveData<>();
    private final MutableLiveData<MediaControlResult> controlResultLiveData = new MutableLiveData<>();

    public MediaControlViewModel(@NonNull Application application) {
        super(application);
        this.preferences = new TimerPreferences(application);
        this.mediaControlManager = new MediaControlManager(application);
        this.mediaControlManager.setListener(this);

        boolean granted = mediaControlManager.checkPermission();
        isPermissionGrantedLiveData.setValue(granted);
        if (!granted) {
            controlResultLiveData.setValue(MediaControlResult.accessRequired());
        }
    }

    public LiveData<Boolean> isPermissionGranted() {
        return isPermissionGrantedLiveData;
    }

    public LiveData<MediaSessionInfo> getDetectedSession() {
        return detectedSessionLiveData;
    }

    public LiveData<MediaControlResult> getControlResult() {
        return controlResultLiveData;
    }

    public LiveData<Long> getVolumeStateVersion() {
        return SleepTimerService.getVolumeStateVersionLiveData();
    }

    public boolean isAutoMuteFallbackEnabled() {
        return preferences.isAutoMuteFallbackEnabled();
    }

    public void setAutoMuteFallbackEnabled(boolean enabled) {
        preferences.setAutoMuteFallbackEnabled(enabled);
    }

    public boolean isGoHomeOnExpiryEnabled() {
        return preferences.isGoHomeOnExpiryEnabled();
    }

    public void setGoHomeOnExpiryEnabled(boolean enabled) {
        preferences.setGoHomeOnExpiryEnabled(enabled);
    }

    public boolean hasPendingVolumeRestore() {
        return preferences.hasPendingVolumeRestore();
    }

    public int getPendingRestoreVolumePercent() {
        if (!preferences.hasPendingVolumeRestore()) {
            return 0;
        }
        return MediaStopPlanner.toVolumePercent(
                preferences.getPendingRestoreVolume(),
                preferences.getPendingRestoreMaxVolume()
        );
    }

    public int restoreMutedVolume() {
        int restoredPct = MediaControlManager.restoreMutedVolume(getApplication());
        SleepTimerService.notifyVolumeStateChanged();
        return restoredPct;
    }

    public void checkAndRefresh() {
        boolean granted = mediaControlManager.checkPermission();
        isPermissionGrantedLiveData.setValue(granted);
        if (granted) {
            mediaControlManager.registerSessionListener();
        } else {
            mediaControlManager.unregisterSessionListener();
        }
        mediaControlManager.refreshActiveSessions();
    }

    public void onStart() {
        mediaControlManager.registerSessionListener();
        mediaControlManager.refreshActiveSessions();
    }

    public void onStop() {
        mediaControlManager.unregisterSessionListener();
    }

    public void refreshSessions() {
        mediaControlManager.refreshActiveSessions();
    }

    public void pauseActiveMedia() {
        mediaControlManager.pauseActiveMedia(result -> SleepTimerService.notifyVolumeStateChanged());
    }

    @Override
    public void onSessionDetected(@Nullable MediaSessionInfo sessionInfo) {
        detectedSessionLiveData.postValue(sessionInfo);
    }

    @Override
    public void onControlResult(@NonNull MediaControlResult result) {
        controlResultLiveData.postValue(result);
    }

    @Override
    public void onPermissionStatusChanged(boolean isGranted) {
        isPermissionGrantedLiveData.postValue(isGranted);
    }

    @Override
    protected void onCleared() {
        super.onCleared();
        mediaControlManager.cleanup();
    }
}
