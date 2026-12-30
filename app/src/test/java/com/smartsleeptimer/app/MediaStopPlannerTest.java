package com.smartsleeptimer.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.AudioManager;

import com.smartsleeptimer.app.media.MediaStopPlanner;
import com.smartsleeptimer.app.media.MediaStopPlanner.StopTier;

import org.junit.Test;

import java.util.List;

/**
 * Unit tests verifying the 4-tier universal media stop escalation logic,
 * active-call safety guards, non-session audio handling, and volume fade math.
 */
public class MediaStopPlannerTest {

    @Test
    public void testPhoneCallSafetyGuard() {
        assertTrue(MediaStopPlanner.isPhoneCallActive(AudioManager.MODE_IN_CALL));
        assertTrue(MediaStopPlanner.isPhoneCallActive(AudioManager.MODE_IN_COMMUNICATION));
        assertTrue(MediaStopPlanner.isPhoneCallActive(AudioManager.MODE_RINGTONE));
        assertFalse(MediaStopPlanner.isPhoneCallActive(AudioManager.MODE_NORMAL));
    }

    @Test
    public void testIsAnyMediaActiveCoversNonSessionAudio() {
        assertTrue(MediaStopPlanner.isAnyMediaActive(true, false));
        assertTrue(MediaStopPlanner.isAnyMediaActive(false, true));
        assertTrue(MediaStopPlanner.isAnyMediaActive(true, true));
        assertFalse(MediaStopPlanner.isAnyMediaActive(false, false));
    }

    @Test
    public void testEscalationStopsWhenMediaNoLongerActive() {
        assertEquals(StopTier.DONE, MediaStopPlanner.determineNextTier(false, false, true, StopTier.MEDIA_SESSION, true, false));
        assertEquals(StopTier.DONE, MediaStopPlanner.determineNextTier(false, false, true, StopTier.MEDIA_KEY, true, false));
        assertEquals(StopTier.DONE, MediaStopPlanner.determineNextTier(false, false, false, StopTier.AUDIO_FOCUS, true, false));
        assertEquals(StopTier.DONE, MediaStopPlanner.determineNextTier(false, false, false, StopTier.VOLUME_MUTE, true, false));
    }

    @Test
    public void testEscalationAcrossAllTiersForStubbornApp() {
        // Tier 1 (MediaSession) didn't stop Prime Video -> Tier 2 (MediaKey)
        assertEquals(StopTier.MEDIA_KEY,
                MediaStopPlanner.determineNextTier(true, true, true, StopTier.MEDIA_SESSION, true, false));

        // Tier 2 (MediaKey) didn't stop it -> Tier 3 (AudioFocus)
        assertEquals(StopTier.AUDIO_FOCUS,
                MediaStopPlanner.determineNextTier(true, true, true, StopTier.MEDIA_KEY, true, false));

        // Tier 3 (AudioFocus) didn't stop raw MediaPlayer app -> Tier 4 (VolumeMute) when Home-exit disabled
        assertEquals(StopTier.VOLUME_MUTE,
                MediaStopPlanner.determineNextTier(false, true, true, StopTier.AUDIO_FOCUS, false, true, false));

        // Tier 3 -> EXIT_HOME when foreground Home-exit is available
        assertEquals(StopTier.EXIT_HOME,
                MediaStopPlanner.determineNextTier(false, true, false, StopTier.AUDIO_FOCUS, true, true, false));

        // EXIT_HOME still leaves background audio active -> VOLUME_MUTE
        assertEquals(StopTier.VOLUME_MUTE,
                MediaStopPlanner.determineNextTier(false, true, false, StopTier.EXIT_HOME, true, true, false));

        // EXIT_HOME stopped foreground video and audio -> DONE
        assertEquals(StopTier.DONE,
                MediaStopPlanner.determineNextTier(false, false, false, StopTier.EXIT_HOME, true, true, false));

        // If still active after mute -> FAILED
        assertEquals(StopTier.FAILED,
                MediaStopPlanner.determineNextTier(false, true, true, StopTier.VOLUME_MUTE, true, false));
    }

    @Test
    public void testAutoMuteDisabledOrFixedVolumeSkipsMuteFallback() {
        assertEquals(StopTier.FAILED,
                MediaStopPlanner.determineNextTier(false, true, true, StopTier.AUDIO_FOCUS, false, false));

        assertEquals(StopTier.FAILED,
                MediaStopPlanner.determineNextTier(false, true, true, StopTier.AUDIO_FOCUS, true, true));
    }

    @Test
    public void testVolumeFadeStepsMonotonicToZero() {
        List<Integer> steps = MediaStopPlanner.computeVolumeFadeSteps(15, 6);
        assertFalse(steps.isEmpty());
        assertEquals(Integer.valueOf(0), steps.get(steps.size() - 1));
        int prev = 15;
        for (int level : steps) {
            assertTrue("Fade steps must strictly decrease", level < prev);
            assertTrue("Fade steps must stay non-negative", level >= 0);
            prev = level;
        }

        // Volume 1 fades directly to 0
        List<Integer> singleStep = MediaStopPlanner.computeVolumeFadeSteps(1, 6);
        assertEquals(1, singleStep.size());
        assertEquals(Integer.valueOf(0), singleStep.get(0));

        // Volume 0 produces empty list
        assertTrue(MediaStopPlanner.computeVolumeFadeSteps(0, 6).isEmpty());
    }

    @Test
    public void testVolumePercentAndClamping() {
        assertEquals(53, MediaStopPlanner.toVolumePercent(8, 15));
        assertEquals(100, MediaStopPlanner.toVolumePercent(15, 15));
        assertEquals(0, MediaStopPlanner.toVolumePercent(0, 15));
        assertEquals(0, MediaStopPlanner.toVolumePercent(5, 0));

        assertEquals(15, MediaStopPlanner.clampVolume(20, 15));
        assertEquals(0, MediaStopPlanner.clampVolume(-3, 15));
        assertEquals(7, MediaStopPlanner.clampVolume(7, 15));
    }
}
