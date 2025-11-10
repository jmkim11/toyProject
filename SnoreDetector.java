package com.example.snoredetector.utils;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import org.jtransforms.fft.DoubleFFT_1D;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Revised SnoreDetector implements a more research‑driven approach for
 * snoring and apnea/hypopnea detection.  Key changes include:
 *
 * <ul>
 *   <li>Frequency bands now follow the low (40–300 Hz) and mid (301–850 Hz)
 *       ranges suggested in recent literature, rather than the original
 *       80–500 Hz band.  Snoring energy is calculated over both bands,
 *       while noise energy is taken from a high‑frequency range (1–2 kHz).
 *   <li>The detection threshold difference between snore and noise bands has
 *       been reduced to 5 dB to align with the 3 dB–5 dB dip used for
 *       respiratory event detection【741552520771977†L324-L333】.
 *   <li>Danger and warning durations have been extended to match the
 *       American Academy of Sleep Medicine (AASM) requirement that
 *       respiratory events last ≥ 10 s【526670481207818†L467-L504】.  Warnings now start
 *       at ~5 s of continuous silence and danger at ~10 s.  Continuous
 *       snoring longer than the danger duration is treated as a warning
 *       rather than danger, since apnea/hypopnea corresponds to a pause in
 *       airflow.
 *   <li>An additional silence streak counter tracks periods of low‐amplitude
 *       audio; danger is triggered when this counter exceeds the danger
 *       duration.  This more faithfully models apnea/hypopnea, which is
 *       defined as a cessation or significant reduction of airflow lasting
 *       at least 10 s【526670481207818†L467-L504】.
 * </ul>
 */
public class SnoreDetector {

    public interface Listener {
        void onFrame(double rms, double peakHz, State state, boolean isSnoreFrame);
        void onStateChanged(State newState);
    }

    public enum State { NORMAL, WARNING, DANGER }
    public enum Profile { CONSERVATIVE, BALANCED, SENSITIVE }

    // Audio configuration
    private static final int SAMPLE_RATE = 16000;
    private static final int FRAME_MS = 20;
    private static final int FRAME_SIZE = SAMPLE_RATE * FRAME_MS / 1000;
    private static final int CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int FORMAT  = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FFT_SIZE = 512;
    private final DoubleFFT_1D fft;
    private final double[] fftBuffer = new double[FFT_SIZE];
    private final double[] window = new double[FRAME_SIZE];

    // Frequency bands based on snoring literature.  Snoring is most
    // commonly observed below 850 Hz【142813175733430†L421-L424】.  We therefore
    // accumulate energy from 40–850 Hz for snoring and 1–2 kHz for noise.
    private static final double SNORE_BAND_MIN_HZ = 40.0;
    private static final double SNORE_BAND_MAX_HZ = 850.0;
    private static final double NOISE_BAND_MIN_HZ = 1000.0;
    private static final double NOISE_BAND_MAX_HZ = 2000.0;

    /**
     * The difference in average energy (in dB) between the snore band and
     * noise band required to classify a frame as a snore.  Many systems
     * detect respiratory events using 3 dB dips【741552520771977†L324-L333】;
     * here we adopt 5 dB to provide additional margin without being overly
     * restrictive.
     */
    private static final double SNORE_DB_THRESHOLD = 5.0;

    // Amplitude floors per profile.  These are used to clamp the
    // dynamically computed RMS thresholds.  Slightly increased from the
    // original values.
    private static final double AMP_FLOOR_CONSERVATIVE = 500.0;
    private static final double AMP_FLOOR_BALANCED     = 350.0;
    private static final double AMP_FLOOR_SENSITIVE    = 250.0;

    // Duration thresholds (milliseconds).  Extended to align with AASM
    // guidelines for apnea/hypopnea (≥10 s)【526670481207818†L467-L504】.  Warnings
    // trigger at roughly half of the danger threshold.
    private static final long WARN_FLOOR_CONSERVATIVE_MS = 6000;
    private static final long DANG_FLOOR_CONSERVATIVE_MS = 12000;
    private static final long WARN_FLOOR_BALANCED_MS     = 5000;
    private static final long DANG_FLOOR_BALANCED_MS     = 10000;
    private static final long WARN_FLOOR_SENSITIVE_MS    = 4000;
    private static final long DANG_FLOOR_SENSITIVE_MS    = 8000;

    // Calibration constants
    private static final int CAL_SECONDS = 10;
    private static final int CAL_FRAMES  = (1000 / FRAME_MS) * CAL_SECONDS;

    private final Listener listener;
    private final Profile profile;
    private AudioRecord recorder;
    private Thread worker;
    private volatile boolean running = false;

    // dynamic thresholds
    private double ampThreshold;
    private long warnDurationMs;
    private long dangDurationMs;

    // streak tracking
    private long snoreStreakMs = 0;
    private long silenceStreakMs = 0;
    private State state = State.NORMAL;

    // calibration variables
    private int calCount = 0;
    private final List<Double> calRms = new ArrayList<>();
    private double baselineRms = 0.0;

    public SnoreDetector(Context ctx, Listener l) {
        this(ctx, l, Profile.BALANCED);
    }

    /**
     * Constructs a new SnoreDetector.  A Context parameter is retained for
     * future expansion (e.g. accessing resources) but is not used directly.
     */
    public SnoreDetector(Context ctx, Listener l, Profile p) {
        this.listener = l;
        this.profile = p;
        this.fft = new DoubleFFT_1D(FFT_SIZE);
        createHannWindow();
        // Initialize thresholds according to profile
        switch (profile) {
            case CONSERVATIVE:
                ampThreshold = AMP_FLOOR_CONSERVATIVE;
                warnDurationMs = WARN_FLOOR_CONSERVATIVE_MS;
                dangDurationMs = DANG_FLOOR_CONSERVATIVE_MS;
                break;
            case SENSITIVE:
                ampThreshold = AMP_FLOOR_SENSITIVE;
                warnDurationMs = WARN_FLOOR_SENSITIVE_MS;
                dangDurationMs = DANG_FLOOR_SENSITIVE_MS;
                break;
            case BALANCED:
            default:
                ampThreshold = AMP_FLOOR_BALANCED;
                warnDurationMs = WARN_FLOOR_BALANCED_MS;
                dangDurationMs = DANG_FLOOR_BALANCED_MS;
        }
    }

    private void createHannWindow() {
        for (int i = 0; i < FRAME_SIZE; i++) {
            window[i] = 0.5 * (1 - Math.cos(2 * Math.PI * i / (FRAME_SIZE - 1)));
        }
    }

    @SuppressLint("MissingPermission")
    public synchronized void start() {
        if (running) return;
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, FORMAT);
        int bufSize = Math.max(minBuf, FRAME_SIZE * 4);
        recorder = new AudioRecord(MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, CHANNEL, FORMAT, bufSize);
        recorder.startRecording();
        running = true;
        worker = new Thread(this::loop, "SnoreDetector");
        worker.start();
    }

    public synchronized void stop() {
        running = false;
        if (worker != null) {
            try { worker.join(500); } catch (InterruptedException ignored) {}
            worker = null;
        }
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
        snoreStreakMs = 0;
        silenceStreakMs = 0;
        state = State.NORMAL;
        calCount = 0;
        calRms.clear();
        baselineRms = 0.0;
    }

    public double getAmpThreshold() { return ampThreshold; }
    public long getWarnDurationMs() { return warnDurationMs; }
    public long getDangDurationMs() { return dangDurationMs; }

    private void loop() {
        short[] frame = new short[FRAME_SIZE];
        while (running) {
            int read = recorder.read(frame, 0, FRAME_SIZE);
            if (read <= 0) continue;

            double rms = computeRms(frame, read);

            // calibration: gather baseline RMS during quiet period
            if (calCount < CAL_FRAMES) {
                calCount++;
                baselineRms += rms;
                calRms.add(rms);
                if (calCount == CAL_FRAMES) finalizeCalibration();
                notifyFrame(rms, 0, state, false);
                continue;
            }

            FftFeatures features = analyzeFft(frame, read);
            boolean isLoudEnough = rms > ampThreshold;
            boolean isSnoreFrequency = features.snoreEnergy > features.noiseEnergy + SNORE_DB_THRESHOLD;
            boolean isSnore = isLoudEnough && isSnoreFrequency;

            long frameMs = FRAME_MS;
            if (isSnore) {
                snoreStreakMs += frameMs;
                silenceStreakMs = 0;
            } else {
                silenceStreakMs += frameMs;
                snoreStreakMs = 0;
            }

            State newState;
            // Apnea/hypopnea detection: sustained silence triggers danger/warning
            if (silenceStreakMs >= dangDurationMs) {
                newState = State.DANGER;
            } else if (silenceStreakMs >= warnDurationMs) {
                newState = State.WARNING;
            } else if (snoreStreakMs >= dangDurationMs) {
                // Continuous loud snoring may indicate elevated risk but not
                // necessarily apnea; classify as warning rather than danger.
                newState = State.WARNING;
            } else {
                newState = State.NORMAL;
            }

            if (newState != state) {
                state = newState;
                notifyState(state);
            }
            notifyFrame(rms, features.peakHz, state, isSnore);
        }
    }

    private static class FftFeatures {
        double snoreEnergy = 0;
        double noiseEnergy = 0;
        double peakHz = 0;
    }

    private FftFeatures analyzeFft(short[] pcmFrame, int read) {
        for (int i = 0; i < read; i++) {
            fftBuffer[i] = pcmFrame[i] * window[i];
        }
        for (int i = read; i < FFT_SIZE; i++) {
            fftBuffer[i] = 0;
        }
        fft.realForward(fftBuffer);

        double snoreEnergySum = 0;
        int snoreBinCount = 0;
        double noiseEnergySum = 0;
        int noiseBinCount = 0;
        double maxSnoreMag = -1;
        double peakHz = 0;

        for (int k = 1; k < FFT_SIZE / 2; k++) {
            double real = fftBuffer[2 * k];
            double imag = fftBuffer[2 * k + 1];
            double magnitude = Math.sqrt(real * real + imag * imag);
            double db = 20 * Math.log10(magnitude + 1e-6);
            double freq = (double) k * SAMPLE_RATE / FFT_SIZE;

            if (freq >= SNORE_BAND_MIN_HZ && freq <= SNORE_BAND_MAX_HZ) {
                snoreEnergySum += db;
                snoreBinCount++;
                if (magnitude > maxSnoreMag) {
                    maxSnoreMag = magnitude;
                    peakHz = freq;
                }
            } else if (freq >= NOISE_BAND_MIN_HZ && freq <= NOISE_BAND_MAX_HZ) {
                noiseEnergySum += db;
                noiseBinCount++;
            }
        }
        FftFeatures features = new FftFeatures();
        features.snoreEnergy = (snoreBinCount > 0) ? (snoreEnergySum / snoreBinCount) : -100.0;
        features.noiseEnergy = (noiseBinCount > 0) ? (noiseEnergySum / noiseBinCount) : -100.0;
        features.peakHz = peakHz;
        return features;
    }

    private void finalizeCalibration() {
        baselineRms /= Math.max(1, calCount);
        Collections.sort(calRms);
        double noiseP95 = calRms.get(Math.max(0, (int)(calRms.size()*0.95) - 1));
        double mean = 0;
        for (double v : calRms) mean += v;
        mean /= Math.max(1, calRms.size());
        double var = 0;
        for (double v : calRms) var += (v - mean) * (v - mean);
        var /= Math.max(1, calRms.size());
        double sigma = Math.sqrt(var);
        double profileFloor =
                (profile == Profile.CONSERVATIVE) ? AMP_FLOOR_CONSERVATIVE :
                        (profile == Profile.SENSITIVE)    ? AMP_FLOOR_SENSITIVE :
                                AMP_FLOOR_BALANCED;
        ampThreshold = Math.max(Math.max(noiseP95 + 2 * sigma, baselineRms * 1.6), profileFloor);
        Log.i("SnoreDetector", "Calibration finished. RMS Threshold set to: " + ampThreshold);
        long warnFloor =
                (profile == Profile.CONSERVATIVE) ? WARN_FLOOR_CONSERVATIVE_MS :
                        (profile == Profile.SENSITIVE)    ? WARN_FLOOR_SENSITIVE_MS :
                                WARN_FLOOR_BALANCED_MS;
        long dangFloor =
                (profile == Profile.CONSERVATIVE) ? DANG_FLOOR_CONSERVATIVE_MS :
                        (profile == Profile.SENSITIVE)    ? DANG_FLOOR_SENSITIVE_MS :
                                DANG_FLOOR_BALANCED_MS;
        warnDurationMs = Math.max(40L * FRAME_MS, warnFloor);
        dangDurationMs = Math.max(120L * FRAME_MS, dangFloor);
    }

    private static double computeRms(short[] buf, int n) {
        if (n <= 0) return 0;
        double acc = 0;
        for (int i = 0; i < n; i++) {
            double x = buf[i];
            acc += x * x;
        }
        return Math.sqrt(acc / n);
    }

    private void notifyFrame(double rms, double hz, State s, boolean isSnoreFrame) {
        if (listener != null) listener.onFrame(rms, hz, s, isSnoreFrame);
    }

    private void notifyState(State s) {
        if (listener != null) listener.onStateChanged(s);
    }
}