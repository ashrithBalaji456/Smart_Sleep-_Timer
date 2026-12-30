package com.smartsleeptimer.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.widget.TextViewCompat;
import androidx.lifecycle.ViewModelProvider;

import com.smartsleeptimer.app.media.MediaAccessHelper;
import com.smartsleeptimer.app.media.MediaControlManager;
import com.smartsleeptimer.app.media.MediaControlResult;
import com.smartsleeptimer.app.media.MediaSessionInfo;
import com.smartsleeptimer.app.model.TimerState;
import com.smartsleeptimer.app.ui.CircularTimerView;
import com.smartsleeptimer.app.ui.CustomDurationDialog;
import com.smartsleeptimer.app.util.TimeFormatter;
import com.smartsleeptimer.app.viewmodel.MediaControlViewModel;
import com.smartsleeptimer.app.viewmodel.SleepTimerViewModel;

import java.util.concurrent.TimeUnit;

/**
 * Main Activity of Smart Sleep Timer.
 * Coordinates Phase 1 countdown timer with circular view, Phase 2 media test card,
 * Phase 3 background SleepTimerService, and Phase 4 automatic media pause outcome presentation.
 */
public class MainActivity extends AppCompatActivity {

    private static final int RC_POST_NOTIFICATIONS = 101;

    // ViewModels
    private SleepTimerViewModel timerViewModel;
    private MediaControlViewModel mediaViewModel;

    // Phase 1: Timer UI Components
    private CircularTimerView circularTimerView;
    private TextView tvCountdownDisplay;
    private TextView tvTargetDurationLabel;
    private TextView tvStatusBadge;

    // Action Buttons
    private Button btnStart;
    private LinearLayout layoutActiveControls;
    private Button btnPause;
    private Button btnResume;
    private Button btnCancel;

    // Preset Buttons
    private Button btnPreset15m;
    private Button btnPreset30m;
    private Button btnPreset45m;
    private Button btnPreset1h;
    private Button btnPreset2h;
    private Button btnPresetCustom;
    private Button btnPreset30sTest;

    // Phase 2: Media Control Section Views
    private TextView tvMediaAccessBadge;
    private LinearLayout layoutPermissionPrompt;
    private Button btnGrantAccess;
    private LinearLayout layoutLockScreenPrompt;
    private TextView tvLockScreenDesc;
    private Button btnFixLockScreen;
    private TextView tvDetectedAppName;
    private TextView tvDetectedTrackInfo;
    private Button btnRefreshSessions;
    private Button btnTestPauseAudio;
    private SwitchCompat switchAutoMuteFallback;
    private SwitchCompat switchGoHomeVideo;
    private Button btnRestoreVolume;
    private TextView tvMediaResultMessage;

    // Phase 4: Timer Completion Outcome Views
    private LinearLayout cardCompletionOutcome;
    private TextView tvCompletionHeader;
    private TextView tvCompletionMessage;
    private Button btnStartNewTimer;
    private Button btnRestoreVolumeOutcome;

    private static final long DURATION_15M = TimeUnit.MINUTES.toMillis(15);
    private static final long DURATION_30M = TimeUnit.MINUTES.toMillis(30);
    private static final long DURATION_45M = TimeUnit.MINUTES.toMillis(45);
    private static final long DURATION_1H = TimeUnit.HOURS.toMillis(1);
    private static final long DURATION_2H = TimeUnit.HOURS.toMillis(2);
    private static final long DURATION_30S = TimeUnit.SECONDS.toMillis(30);

    private long currentSelectedDuration = DURATION_30M;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        initViews();
        setupViewModels();
        setupListeners();
    }

    private void initViews() {
        // Phase 1 views
        circularTimerView = findViewById(R.id.circularTimerView);
        tvCountdownDisplay = findViewById(R.id.tvCountdownDisplay);
        tvTargetDurationLabel = findViewById(R.id.tvTargetDurationLabel);
        tvStatusBadge = findViewById(R.id.tvStatusBadge);

        btnStart = findViewById(R.id.btnStart);
        layoutActiveControls = findViewById(R.id.layoutActiveControls);
        btnPause = findViewById(R.id.btnPause);
        btnResume = findViewById(R.id.btnResume);
        btnCancel = findViewById(R.id.btnCancel);

        btnPreset15m = findViewById(R.id.btnPreset15m);
        btnPreset30m = findViewById(R.id.btnPreset30m);
        btnPreset45m = findViewById(R.id.btnPreset45m);
        btnPreset1h = findViewById(R.id.btnPreset1h);
        btnPreset2h = findViewById(R.id.btnPreset2h);
        btnPresetCustom = findViewById(R.id.btnPresetCustom);
        btnPreset30sTest = findViewById(R.id.btnPreset30sTest);

        // Phase 2 views
        tvMediaAccessBadge = findViewById(R.id.tvMediaAccessBadge);
        layoutPermissionPrompt = findViewById(R.id.layoutPermissionPrompt);
        btnGrantAccess = findViewById(R.id.btnGrantAccess);
        layoutLockScreenPrompt = findViewById(R.id.layoutLockScreenPrompt);
        tvLockScreenDesc = findViewById(R.id.tvLockScreenDesc);
        btnFixLockScreen = findViewById(R.id.btnFixLockScreen);
        tvDetectedAppName = findViewById(R.id.tvDetectedAppName);
        tvDetectedTrackInfo = findViewById(R.id.tvDetectedTrackInfo);
        btnRefreshSessions = findViewById(R.id.btnRefreshSessions);
        btnTestPauseAudio = findViewById(R.id.btnTestPauseAudio);
        switchAutoMuteFallback = findViewById(R.id.switchAutoMuteFallback);
        switchGoHomeVideo = findViewById(R.id.switchGoHomeVideo);
        btnRestoreVolume = findViewById(R.id.btnRestoreVolume);
        tvMediaResultMessage = findViewById(R.id.tvMediaResultMessage);

        // Phase 4 views
        cardCompletionOutcome = findViewById(R.id.cardCompletionOutcome);
        tvCompletionHeader = findViewById(R.id.tvCompletionHeader);
        tvCompletionMessage = findViewById(R.id.tvCompletionMessage);
        btnStartNewTimer = findViewById(R.id.btnStartNewTimer);
        btnRestoreVolumeOutcome = findViewById(R.id.btnRestoreVolumeOutcome);
    }

    private void setupViewModels() {
        // Phase 1 + 3: Sleep Timer ViewModel (connected to SleepTimerService)
        timerViewModel = new ViewModelProvider(this).get(SleepTimerViewModel.class);

        timerViewModel.getRemainingMillis().observe(this, remainingMillis -> {
            if (remainingMillis != null) {
                tvCountdownDisplay.setText(TimeFormatter.formatTime(remainingMillis));
            }
        });

        timerViewModel.getProgressFraction().observe(this, progressFraction -> {
            if (progressFraction != null) {
                circularTimerView.setProgress(progressFraction, true);
            }
        });

        timerViewModel.getSelectedDuration().observe(this, duration -> {
            if (duration != null) {
                currentSelectedDuration = duration;
                tvTargetDurationLabel.setText(getString(R.string.preset_header) + ": " + TimeFormatter.formatDurationLabel(duration));
                updatePresetButtonStyles(duration);
            }
        });

        timerViewModel.getTimerState().observe(this, this::renderTimerState);

        // Phase 4: Observe auto-pause completion result
        timerViewModel.getLastCompletionResult().observe(this, this::renderCompletionOutcome);

        // Phase 2: Media Control ViewModel
        mediaViewModel = new ViewModelProvider(this).get(MediaControlViewModel.class);

        mediaViewModel.isPermissionGranted().observe(this, this::renderPermissionStatus);
        mediaViewModel.getDetectedSession().observe(this, this::renderDetectedSession);
        mediaViewModel.getControlResult().observe(this, this::renderControlResult);
        mediaViewModel.getVolumeStateVersion().observe(this, version -> updateRestoreVolumeVisibility());
    }

    private void setupListeners() {
        // Phase 1 + 3 timer controls
        btnStart.setOnClickListener(v -> {
            if (cardCompletionOutcome != null) {
                cardCompletionOutcome.setVisibility(View.GONE);
            }
            checkAndRequestNotificationPermission();
            timerViewModel.startTimer();
        });
        btnPause.setOnClickListener(v -> timerViewModel.pauseTimer());
        btnResume.setOnClickListener(v -> timerViewModel.resumeTimer());
        btnCancel.setOnClickListener(v -> {
            if (cardCompletionOutcome != null) {
                cardCompletionOutcome.setVisibility(View.GONE);
            }
            timerViewModel.cancelTimer();
        });

        // Presets
        btnPreset15m.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(DURATION_15M);
        });
        btnPreset30m.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(DURATION_30M);
        });
        btnPreset45m.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(DURATION_45M);
        });
        btnPreset1h.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(DURATION_1H);
        });
        btnPreset2h.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(DURATION_2H);
        });

        btnPreset30sTest.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(DURATION_30S);
            Toast.makeText(this, "30-Second verification timer selected", Toast.LENGTH_SHORT).show();
        });

        btnPresetCustom.setOnClickListener(v -> {
            hideCompletionCard();
            showCustomDurationDialog();
        });

        // Phase 4: Start New Timer action button on completion card
        btnStartNewTimer.setOnClickListener(v -> {
            hideCompletionCard();
            timerViewModel.setDuration(currentSelectedDuration);
        });

        // Phase 2 media controls
        btnGrantAccess.setOnClickListener(v -> {
            Intent settingsIntent = MediaAccessHelper.createNotificationListenerSettingsIntent();
            try {
                startActivity(settingsIntent);
            } catch (Exception e) {
                Toast.makeText(this, "Unable to open notification settings directly.", Toast.LENGTH_SHORT).show();
            }
        });

        btnRefreshSessions.setOnClickListener(v -> mediaViewModel.refreshSessions());
        btnTestPauseAudio.setOnClickListener(v -> mediaViewModel.pauseActiveMedia());

        if (switchAutoMuteFallback != null) {
            switchAutoMuteFallback.setChecked(mediaViewModel.isAutoMuteFallbackEnabled());
            switchAutoMuteFallback.setOnCheckedChangeListener((buttonView, isChecked) ->
                    mediaViewModel.setAutoMuteFallbackEnabled(isChecked));
        }

        syncGoHomeSwitchState();

        View.OnClickListener restoreClickListener = v -> {
            int restoredPct = mediaViewModel.restoreMutedVolume();
            if (restoredPct > 0) {
                Toast.makeText(this, "Media volume restored to " + restoredPct + "%", Toast.LENGTH_SHORT).show();
            }
            updateRestoreVolumeVisibility();
        };
        if (btnRestoreVolume != null) {
            btnRestoreVolume.setOnClickListener(restoreClickListener);
        }
        if (btnRestoreVolumeOutcome != null) {
            btnRestoreVolumeOutcome.setOnClickListener(restoreClickListener);
        }
    }

    private void updateRestoreVolumeVisibility() {
        boolean hasRestore = mediaViewModel != null && mediaViewModel.hasPendingVolumeRestore();
        int pct = hasRestore ? mediaViewModel.getPendingRestoreVolumePercent() : 0;
        String label = pct > 0
                ? getString(R.string.action_restore_volume) + " (" + pct + "%)"
                : getString(R.string.action_restore_volume);

        if (btnRestoreVolume != null) {
            btnRestoreVolume.setVisibility(hasRestore ? View.VISIBLE : View.GONE);
            btnRestoreVolume.setText(label);
        }
        if (btnRestoreVolumeOutcome != null) {
            btnRestoreVolumeOutcome.setVisibility(hasRestore ? View.VISIBLE : View.GONE);
            btnRestoreVolumeOutcome.setText(label);
        }
    }

    private void updateLockScreenReliabilityPrompt() {
        if (layoutLockScreenPrompt == null || tvLockScreenDesc == null || btnFixLockScreen == null) {
            return;
        }
        if (!MediaAccessHelper.canScheduleExactAlarms(this)) {
            layoutLockScreenPrompt.setVisibility(View.VISIBLE);
            tvLockScreenDesc.setText(R.string.lock_screen_exact_alarm_desc);
            btnFixLockScreen.setText(R.string.btn_fix_exact_alarm);
            btnFixLockScreen.setOnClickListener(v -> openSettingsSafely(
                    MediaAccessHelper.createExactAlarmSettingsIntent(this)
            ));
        } else if (!MediaAccessHelper.isIgnoringBatteryOptimizations(this)) {
            layoutLockScreenPrompt.setVisibility(View.VISIBLE);
            tvLockScreenDesc.setText(R.string.lock_screen_battery_desc);
            btnFixLockScreen.setText(R.string.btn_fix_battery_opt);
            btnFixLockScreen.setOnClickListener(v -> openSettingsSafely(
                    MediaAccessHelper.createBatteryOptimizationSettingsIntent(this)
            ));
        } else {
            layoutLockScreenPrompt.setVisibility(View.GONE);
        }
    }

    private final CompoundButton.OnCheckedChangeListener goHomeCheckedListener = (buttonView, isChecked) -> {
        if (mediaViewModel == null) return;
        mediaViewModel.setGoHomeOnExpiryEnabled(isChecked);
        if (isChecked && !MediaAccessHelper.canDrawOverlays(this)) {
            Toast.makeText(
                    this,
                    "Grant 'Display over other apps' so timer can exit looping videos to Home.",
                    Toast.LENGTH_LONG
            ).show();
            openSettingsSafely(MediaAccessHelper.createOverlayPermissionSettingsIntent(this));
        }
    };

    private void syncGoHomeSwitchState() {
        if (switchGoHomeVideo == null || mediaViewModel == null) {
            return;
        }
        boolean active = mediaViewModel.isGoHomeOnExpiryEnabled() && MediaAccessHelper.canDrawOverlays(this);
        switchGoHomeVideo.setOnCheckedChangeListener(null);
        switchGoHomeVideo.setChecked(active);
        switchGoHomeVideo.setOnCheckedChangeListener(goHomeCheckedListener);
    }

    private void openSettingsSafely(Intent intent) {
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Unable to open system settings directly.", Toast.LENGTH_SHORT).show();
        }
    }

    private void hideCompletionCard() {
        if (cardCompletionOutcome != null) {
            cardCompletionOutcome.setVisibility(View.GONE);
        }
    }

    private void checkAndRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                        this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        RC_POST_NOTIFICATIONS
                );
            }
        }
    }

    private void renderPermissionStatus(Boolean isGranted) {
        boolean granted = Boolean.TRUE.equals(isGranted);
        if (granted) {
            tvMediaAccessBadge.setText(R.string.media_access_granted);
            setBadgeStyle(tvMediaAccessBadge, R.color.status_completed, R.color.status_completed_bg);
            layoutPermissionPrompt.setVisibility(View.GONE);
        } else {
            tvMediaAccessBadge.setText(R.string.media_access_required);
            setBadgeStyle(tvMediaAccessBadge, R.color.status_paused, R.color.status_paused_bg);
            layoutPermissionPrompt.setVisibility(View.VISIBLE);
        }
    }

    private void renderDetectedSession(MediaSessionInfo sessionInfo) {
        if (sessionInfo != null) {
            tvDetectedAppName.setText(sessionInfo.getAppName());
            String details = sessionInfo.getDisplayTitle() + " (" + sessionInfo.getPlaybackStateText() + ")";
            tvDetectedTrackInfo.setText(details);
        } else {
            tvDetectedAppName.setText(R.string.no_media_detected);
            tvDetectedTrackInfo.setText("No active session");
        }
    }

    private void renderControlResult(MediaControlResult result) {
        if (result == null) return;

        tvMediaResultMessage.setText(result.getDisplayMessage());

        int textColor;
        switch (result.getStatus()) {
            case PAUSE_CONFIRMED:
            case STOPPED_VIA_AUDIO_FOCUS:
            case MUTED_FALLBACK:
            case TIMER_COMPLETED_PAUSED_CONFIRMED:
            case TIMER_COMPLETED_STOPPED_UNIVERSAL:
            case TIMER_COMPLETED_EXITED_TO_HOME:
            case TIMER_COMPLETED_MUTED_FALLBACK:
            case ACTIVE_SESSION_DETECTED:
                textColor = ContextCompat.getColor(this, R.color.status_completed);
                break;
            case PAUSE_COMMAND_SENT:
                textColor = ContextCompat.getColor(this, R.color.primary_accent);
                break;
            case MEDIA_ACCESS_REQUIRED:
            case PAUSE_COMMAND_UNAVAILABLE:
            case PAUSE_UNCONFIRMED:
            case SKIPPED_ACTIVE_CALL:
            case TIMER_COMPLETED_ACCESS_MISSING:
            case TIMER_COMPLETED_PAUSE_UNCONFIRMED:
            case TIMER_COMPLETED_CALL_ACTIVE:
                textColor = ContextCompat.getColor(this, R.color.status_paused);
                break;
            case UNABLE_TO_CONTROL_SESSION:
            case NO_ACTIVE_SESSION_FOUND:
            case TIMER_COMPLETED_NO_SESSION:
            case TIMER_COMPLETED_PAUSE_FAILED:
            default:
                textColor = ContextCompat.getColor(this, R.color.text_secondary);
                break;
        }
        tvMediaResultMessage.setTextColor(textColor);
        updateRestoreVolumeVisibility();
    }

    private void renderCompletionOutcome(MediaControlResult result) {
        if (cardCompletionOutcome == null) return;

        TimerState currentState = timerViewModel.getTimerState().getValue();
        if (currentState != TimerState.COMPLETED) {
            cardCompletionOutcome.setVisibility(View.GONE);
            return;
        }

        if (result == null) {
            result = timerViewModel.getPersistedCompletionResult();
        }

        if (result != null) {
            cardCompletionOutcome.setVisibility(View.VISIBLE);
            tvCompletionMessage.setText(result.getDisplayMessage());

            switch (result.getStatus()) {
                case TIMER_COMPLETED_PAUSED_CONFIRMED:
                case TIMER_COMPLETED_STOPPED_UNIVERSAL:
                case TIMER_COMPLETED_EXITED_TO_HOME:
                case TIMER_COMPLETED_MUTED_FALLBACK:
                    tvCompletionHeader.setTextColor(ContextCompat.getColor(this, R.color.status_completed));
                    break;
                case TIMER_COMPLETED_PAUSE_UNCONFIRMED:
                case TIMER_COMPLETED_ACCESS_MISSING:
                case TIMER_COMPLETED_CALL_ACTIVE:
                    tvCompletionHeader.setTextColor(ContextCompat.getColor(this, R.color.status_paused));
                    break;
                default:
                    tvCompletionHeader.setTextColor(ContextCompat.getColor(this, R.color.primary_accent));
                    break;
            }
        }
        updateRestoreVolumeVisibility();
    }

    private void showCustomDurationDialog() {
        CustomDurationDialog dialog = new CustomDurationDialog(this, durationMillis -> {
            timerViewModel.setDuration(durationMillis);
            Toast.makeText(MainActivity.this,
                    "Custom timer set to " + TimeFormatter.formatDurationLabel(durationMillis),
                    Toast.LENGTH_SHORT).show();
        });
        dialog.show();
    }

    private void renderTimerState(TimerState state) {
        if (state == null) return;

        switch (state) {
            case READY:
                updateStatusBadge(getString(R.string.status_ready), R.color.status_ready, R.color.status_ready_bg);
                btnStart.setVisibility(View.VISIBLE);
                btnStart.setText(R.string.action_start);
                layoutActiveControls.setVisibility(View.GONE);
                hideCompletionCard();
                break;

            case RUNNING:
                updateStatusBadge(getString(R.string.status_running), R.color.status_running, R.color.status_running_bg);
                btnStart.setVisibility(View.GONE);
                layoutActiveControls.setVisibility(View.VISIBLE);
                btnPause.setVisibility(View.VISIBLE);
                btnResume.setVisibility(View.GONE);
                btnCancel.setVisibility(View.VISIBLE);
                hideCompletionCard();
                break;

            case PAUSED:
                updateStatusBadge(getString(R.string.status_paused), R.color.status_paused, R.color.status_paused_bg);
                btnStart.setVisibility(View.GONE);
                layoutActiveControls.setVisibility(View.VISIBLE);
                btnPause.setVisibility(View.GONE);
                btnResume.setVisibility(View.VISIBLE);
                btnCancel.setVisibility(View.VISIBLE);
                hideCompletionCard();
                break;

            case COMPLETED:
                updateStatusBadge(getString(R.string.status_completed), R.color.status_completed, R.color.status_completed_bg);
                btnStart.setVisibility(View.VISIBLE);
                btnStart.setText(R.string.action_start);
                layoutActiveControls.setVisibility(View.GONE);

                MediaControlResult result = timerViewModel.getLastCompletionResult().getValue();
                if (result == null) {
                    result = timerViewModel.getPersistedCompletionResult();
                }
                renderCompletionOutcome(result);
                break;
        }
    }

    private void updateStatusBadge(String text, int textColorRes, int bgColorRes) {
        tvStatusBadge.setText(text);
        setBadgeStyle(tvStatusBadge, textColorRes, bgColorRes);
    }

    private void setBadgeStyle(TextView badgeView, int textColorRes, int bgColorRes) {
        int textColor = ContextCompat.getColor(this, textColorRes);
        int bgColor = ContextCompat.getColor(this, bgColorRes);
        badgeView.setTextColor(textColor);

        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(100f);
        drawable.setColor(bgColor);
        drawable.setStroke(3, textColor);
        badgeView.setBackground(drawable);
    }

    private void updatePresetButtonStyles(long selectedMillis) {
        setPresetSelected(btnPreset15m, selectedMillis == DURATION_15M);
        setPresetSelected(btnPreset30m, selectedMillis == DURATION_30M);
        setPresetSelected(btnPreset45m, selectedMillis == DURATION_45M);
        setPresetSelected(btnPreset1h, selectedMillis == DURATION_1H);
        setPresetSelected(btnPreset2h, selectedMillis == DURATION_2H);

        boolean isKnownPreset = (selectedMillis == DURATION_15M || selectedMillis == DURATION_30M ||
                selectedMillis == DURATION_45M || selectedMillis == DURATION_1H ||
                selectedMillis == DURATION_2H || selectedMillis == DURATION_30S);
        setPresetSelected(btnPresetCustom, !isKnownPreset);

        // Highlight 30s test chip if selected
        if (selectedMillis == DURATION_30S) {
            int darkText = ContextCompat.getColor(this, R.color.chip_text_selected);
            btnPreset30sTest.setTextColor(darkText);
            btnPreset30sTest.setBackgroundResource(R.drawable.bg_preset_chip_selected);
            TextViewCompat.setCompoundDrawableTintList(btnPreset30sTest, ColorStateList.valueOf(darkText));
        } else {
            int cyanText = ContextCompat.getColor(this, R.color.primary_accent);
            btnPreset30sTest.setTextColor(cyanText);
            btnPreset30sTest.setBackgroundResource(R.drawable.bg_card_rounded);
            TextViewCompat.setCompoundDrawableTintList(btnPreset30sTest, ColorStateList.valueOf(cyanText));
        }
    }

    private void setPresetSelected(Button button, boolean isSelected) {
        if (isSelected) {
            button.setBackgroundResource(R.drawable.bg_preset_chip_selected);
            button.setTextColor(ContextCompat.getColor(this, R.color.chip_text_selected));
        } else {
            button.setBackgroundResource(R.drawable.bg_preset_chip_unselected);
            button.setTextColor(ContextCompat.getColor(this, R.color.chip_text_unselected));
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mediaViewModel != null) {
            mediaViewModel.onStart();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        MediaControlManager.setAppUiForeground(true);
        if (timerViewModel != null) {
            timerViewModel.refreshTimer();
        }
        if (mediaViewModel != null) {
            mediaViewModel.checkAndRefresh();
        }
        syncGoHomeSwitchState();
        updateLockScreenReliabilityPrompt();
        updateRestoreVolumeVisibility();

        // Check if returning to a completed timer
        if (timerViewModel != null && timerViewModel.getTimerState().getValue() == TimerState.COMPLETED) {
            MediaControlResult result = timerViewModel.getLastCompletionResult().getValue();
            if (result == null) {
                result = timerViewModel.getPersistedCompletionResult();
            }
            renderCompletionOutcome(result);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        MediaControlManager.setAppUiForeground(false);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (mediaViewModel != null) {
            mediaViewModel.onStop();
        }
    }
}
