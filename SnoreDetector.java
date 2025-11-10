package com.example.snoredetector.utils;

import android.Manifest;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

import androidx.annotation.RequiresPermission;

/**
 * SnoreDetector captures audio from the microphone and performs simple signal
 * processing to detect snoring events.  It calculates the root mean square
 * (RMS) amplitude and zero crossing rate to estimate whether a given frame
 * contains snoring.  When snoring persists beyond configurable durations
 * the detector escalates through NORMAL → WARNING → DANGER states and
 * triggers haptic feedback via the device vibrator.
 */
public class SnoreDetector {
    /** Possible states of detection. */
    public enum State { NORMAL, WARNING, DANGER }

    // Audio configuration
    private static final int SAMPLE_RATE = 8000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;

    // Detection thresholds.  These were derived from literature: normal breathing
    // occurs around 12–20 breaths per minute, whereas snoring frequencies are
    // typically in the 110–190 Hz range with higher amplitudes【709982339308603†L59-L87】.  See README for details.
    private static final double AMPLITUDE_THRESHOLD = 320;
    private static final double FREQ_MIN = 80;
    private static final double FREQ_MAX = 300;
    private static final long WARNING_DURATION_MS = 800; // 2 seconds
    private static final long DANGER_DURATION_MS = 2000;// 5 seconds


    private final Vibrator vibrator;
    private final Listener listener;
    private AudioRecord recorder;
    private int bufferSize;
    private volatile boolean isRecording;
    private Thread recordingThread;
    private State currentState = State.NORMAL;
    private long snoreStreakMs = 0;
    private long startTimestamp;
    private long endTimestamp;
    private int snoreCount = 0;
    private int normalCount = 0;
    private int warningCount = 0;
    private int dangerCount = 0;

    private double baselineRms = 0;
    private int baselineFrames = 0;
    private int calibrationFrameCount = 0;
    private static final int CALIBRATION_FRAMES = 500;
    public SnoreDetector(Vibrator vibrator, Listener listener) {
        this.vibrator = vibrator;
        this.listener = listener;
        bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        if (bufferSize == AudioRecord.ERROR || bufferSize == AudioRecord.ERROR_BAD_VALUE) {
            bufferSize = SAMPLE_RATE * 2;
        }
    }

    /** Starts recording audio and processing frames. */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void start() {
        recorder = new AudioRecord(MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize);
        recorder.startRecording();
        isRecording = true;
        startTimestamp = System.currentTimeMillis();
        recordingThread = new Thread(() -> {
            short[] buffer = new short[bufferSize];
            while (isRecording) {
                int read = recorder.read(buffer, 0, buffer.length);
                if (read > 0) {
                    double rms  = computeRMS(buffer, read);
                    double freq = computeFFTFrequency(buffer, read);

                    if (calibrationFrameCount < CALIBRATION_FRAMES) {
                        calibrationFrameCount++;
                        baselineRms += rms;
                        if (calibrationFrameCount == CALIBRATION_FRAMES) {
                            baselineRms /= CALIBRATION_FRAMES;
                        }
                        continue; // 아직 감지하지 않음
                    }

                    double warningThreshold = baselineRms * 1.05;
                    double dangerThreshold  = baselineRms * 1.10;

                    // RMS와 주파수 범위로 코골이 여부 판정
                    boolean isSnore = rms > AMPLITUDE_THRESHOLD &&
                            freq >= FREQ_MIN && freq <= FREQ_MAX;
                    long frameMs = (long) ((read / (double) SAMPLE_RATE) * 1000.0);
                    updateStateWithHysteresis(isSnore, frameMs, warningThreshold, dangerThreshold);
                    if (listener != null) listener.onFrame(currentState, rms, freq);
                }
            }
        });
        recordingThread.start();
    }

    /** Stops recording and releases resources. */
    public void stop() {
        isRecording = false;
        endTimestamp = System.currentTimeMillis();
        try {
            if (recordingThread != null) recordingThread.join();
        } catch (InterruptedException ignored) {}
        if (recorder != null) {
            recorder.stop();
            recorder.release();
        }
    }

    private void updateStateWithHysteresis(boolean snoreDetected, long frameMs,
                                           double warningThreshold, double dangerThreshold) {
        if (snoreDetected) {
            snoreStreakMs += frameMs;
        } else {
            // snore가 아닌 프레임에서도 서서히 감소 (예: 절반씩 감소)
            snoreStreakMs = Math.max(0, snoreStreakMs - frameMs / 2);
        }

        State newState;
        if (snoreStreakMs >= DANGER_DURATION_MS) {
            newState = State.DANGER;
        } else if (snoreStreakMs >= WARNING_DURATION_MS) {
            newState = State.WARNING;
        } else {
            newState = State.NORMAL;
        }

        // 카운트 업데이트 및 진동
        if (newState == State.NORMAL) {
            normalCount++;
        } else if (newState == State.WARNING) {
            warningCount++;
            vibrate(200);
        } else {
            dangerCount++;
            vibrate(600);
        }

        // 상태 변경 감지
        if (newState != currentState) {
            currentState = newState;
            if (listener != null) listener.onStateChanged(newState);
        }
    }

    private double computeFFTFrequency(short[] buffer, int length) {
        int n = 1;
        while (n < length) n <<= 1; // FFT 길이를 2의 거듭제곱으로
        double[] re = new double[n];
        double[] im = new double[n];
        for (int i = 0; i < length; i++) {
            re[i] = buffer[i];
            im[i] = 0.0;
        }
        // Cooley–Tukey FFT (간단히 구현)
        for (int m = 2; m <= n; m <<= 1) {
            double angle = -2.0 * Math.PI / m;
            double wre = Math.cos(angle);
            double wim = Math.sin(angle);
            for (int k = 0; k < n; k += m) {
                double tre = 1.0;
                double tim = 0.0;
                for (int j = 0; j < m / 2; j++) {
                    int even = k + j;
                    int odd  = even + m / 2;
                    double ore = re[odd];
                    double oim = im[odd];
                    double tpre = tre * ore - tim * oim;
                    double tpim = tre * oim + tim * ore;
                    re[odd]  = re[even] - tpre;
                    im[odd]  = im[even] - tpim;
                    re[even] += tpre;
                    im[even] += tpim;
                    // 회전수 업데이트
                    double nextTre = tre * wre - tim * wim;
                    tim = tre * wim + tim * wre;
                    tre = nextTre;
                }
            }
        }
        // 주파수 스펙트럼에서 최대값 인덱스 찾기
        int maxIndex = 0;
        double maxMag  = 0.0;
        int half = n / 2;
        for (int i = 1; i < half; i++) {
            double mag = Math.hypot(re[i], im[i]);
            if (mag > maxMag) {
                maxMag   = mag;
                maxIndex = i;
            }
        }
        // 주파수(Hz) 계산: index * sampleRate / FFT size
        return maxIndex * SAMPLE_RATE / (double) n;
    }


    private double computeRMS(short[] buffer, int length) {
        long sumSq = 0;
        for (int i = 0; i < length; i++) sumSq += buffer[i] * buffer[i];
        return Math.sqrt(sumSq / (double) length);
    }
    private void vibrate(long ms) {
        if (vibrator == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            vibrator.vibrate(ms);
        }
    }

    // Getters for results
    public long getStartTimestamp() { return startTimestamp; }
    public long getEndTimestamp() { return endTimestamp; }
    public int getSnoreCount() { return snoreCount; }
    public int getNormalCount() { return normalCount; }
    public int getWarningCount() { return warningCount; }
    public int getDangerCount() { return dangerCount; }

    /** Listener interface used to report state changes and frame metrics to callers. */
    public interface Listener {
        void onStateChanged(State newState);
        void onFrame(State state, double rms, double freq);
    }
}