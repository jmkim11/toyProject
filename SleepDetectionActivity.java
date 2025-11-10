package com.example.snoredetector;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.telephony.SmsManager;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.example.snoredetector.utils.ApiClient;
import com.example.snoredetector.utils.ApiService;
import com.example.snoredetector.utils.SnoreDetector;
import com.google.gson.JsonObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * SleepDetectionActivity provides a UI wrapper around SnoreDetector and
 * aggregates session statistics.  It has been updated to employ AASM
 * respiratory event criteria when generating a sleep score.  Instead of
 * arbitrarily measuring the proportion of time in danger or warning
 * states, the new scoring uses an approximate apnea–hypopnea index (AHI)
 * computed from detected apnea events per hour【526670481207818†L533-L538】.  Mild
 * sleep apnea corresponds to 5–15 events/hour, moderate to 15–30, and
 * severe to ≥ 30【526670481207818†L533-L538】.  Scores map as follows: good (AHI < 5),
 * average (5 ≤ AHI < 15), bad (AHI ≥ 15).
 */
public class SleepDetectionActivity extends AppCompatActivity implements SnoreDetector.Listener {

    private static final String TAG = "SleepDetectionActivity";
    private static final int REQ_PERMISSIONS = 1002;
    private static final long UI_UPDATE_INTERVAL_MS = 200;
    private static final double FRAME_DURATION_SECONDS = 0.02; // 20ms

    private SnoreDetector detector;
    private ApiService apiService;

    // Vibration patterns for warning/danger
    private Vibrator vibrator;
    private static final long[] WARN_VIBRATION_PATTERN = {0, 200};
    private static final long[] DANGER_VIBRATION_PATTERN = {500, 700, 200, 700};

    // Snore counting flag
    private boolean isCurrentlyOnSnoreFrame = false;

    // UI elements
    private View rootLayout;
    private TextView tvState;
    private TextView tvRms;
    private TextView tvFreq;
    private Button btnStart;
    private Button btnStop;

    // State
    private volatile boolean running = false;
    private int userId = -1;
    private String startedAtTime;
    private long lastUiUpdateTime = 0;

    // Apnea configuration and caregiver info
    private boolean isApnea = false;
    private String caregiverPhone = null;
    private boolean dangerAlertTriggered = false;

    // Aggregated results
    private long snoreEventCount = 0;
    private double normalTimeSeconds = 0.0;
    private double warningTimeSeconds = 0.0;
    private double dangerTimeSeconds = 0.0;

    // Latest values for UI
    private double latestRms = 0.0;
    private double latestPeakHz = 0.0;
    private SnoreDetector.State latestState = SnoreDetector.State.NORMAL;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_sleep_detection);

        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        apiService = ApiClient.getService();

        rootLayout = findViewById(R.id.sleepDetectionRootLayout);
        tvState = findViewById(R.id.textState);
        tvRms = findViewById(R.id.textRMS);
        tvFreq = findViewById(R.id.textFreq);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);

        Intent intent = getIntent();
        userId = intent.getIntExtra("userId", -1);
        isApnea = intent.getBooleanExtra("isApnea", false);
        caregiverPhone = intent.getStringExtra("caregiverPhone");

        if (userId == -1) {
            Toast.makeText(this, "Error: User ID not found.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        detector = new SnoreDetector(this, this, SnoreDetector.Profile.BALANCED);

        btnStart.setOnClickListener(v -> startDetection());
        btnStop.setOnClickListener(v -> stopDetection());
    }

    private String getCurrentTimestamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    private void startDetection() {
        if (!checkAndRequestPermissions()) {
            return;
        }
        if (running) return;
        running = true;
        // reset counters
        snoreEventCount = 0;
        isCurrentlyOnSnoreFrame = false;
        normalTimeSeconds = 0.0;
        warningTimeSeconds = 0.0;
        dangerTimeSeconds = 0.0;
        lastUiUpdateTime = 0;
        dangerAlertTriggered = false;
        startedAtTime = getCurrentTimestamp();
        Toast.makeText(this, "Calibrating… please keep quiet for ~10s", Toast.LENGTH_SHORT).show();
        detector.start();
        btnStart.setEnabled(false);
        btnStop.setEnabled(true);
    }

    private void stopDetection() {
        if (!running) return;
        running = false;
        String endedAtTime = getCurrentTimestamp();
        detector.stop();
        vibrator.cancel();
        Toast.makeText(this, "Detection stopped. Processing results...", Toast.LENGTH_SHORT).show();
        btnStart.setEnabled(true);
        btnStop.setEnabled(false);
        processAndSaveResults(startedAtTime, endedAtTime);
    }

    private void processAndSaveResults(String startedAt, String endedAt) {
        String scoreLabel = calculateScoreLabel();
        int sleepScore = labelToScore(scoreLabel);

        saveResultsToApi(startedAt, endedAt, sleepScore,
                (int) snoreEventCount,
                (int) normalTimeSeconds,
                (int) warningTimeSeconds,
                (int) dangerTimeSeconds);

        launchResultActivity(scoreLabel,
                (int) snoreEventCount,
                (int) normalTimeSeconds,
                (int) warningTimeSeconds,
                (int) dangerTimeSeconds);
    }

    /**
     * Compute a sleep quality label using an approximate AHI.  The AHI is
     * estimated as the number of detected apnea events (snoreEventCount)
     * divided by the total recording time in hours.  Severity thresholds
     * follow the AASM categories【526670481207818†L533-L538】.
     */
    private String calculateScoreLabel() {
        double totalTime = normalTimeSeconds + warningTimeSeconds + dangerTimeSeconds;
        if (totalTime <= 0) return "N/A";
        double hours = totalTime / 3600.0;
        double ahi = (hours > 0) ? snoreEventCount / hours : 0.0;
        if (ahi >= 15.0) {
            return getString(R.string.bad);
        } else if (ahi >= 5.0) {
            return getString(R.string.average);
        } else {
            return getString(R.string.good);
        }
    }

    private int labelToScore(String label) {
        if (label.equals(getString(R.string.good))) {
            return 1;
        } else if (label.equals(getString(R.string.average))) {
            return 2;
        } else if (label.equals(getString(R.string.bad))) {
            return 3;
        } else {
            return 0;
        }
    }

    private void saveResultsToApi(String startedAt, String endedAt, int sleepScore,
                                  int snoreCount, int normalTime, int warningTime, int dangerTime) {
        JsonObject body = new JsonObject();
        body.addProperty("userId", userId);
        body.addProperty("startedAt", startedAt);
        body.addProperty("endedAt", endedAt);
        body.addProperty("snoreCount", snoreCount);
        body.addProperty("normalCount", normalTime);
        body.addProperty("warningCount", warningTime);
        body.addProperty("dangerCount", dangerTime);
        body.addProperty("sleepScore", sleepScore);
        Log.d(TAG, "Saving results: " + body.toString());
        apiService.saveResults(body).enqueue(new Callback<JsonObject>() {
            @Override
            public void onResponse(Call<JsonObject> call, Response<JsonObject> response) {
                if (response.isSuccessful() && response.body() != null && response.body().get("success").getAsBoolean()) {
                    Log.i(TAG, "Results saved successfully.");
                } else {
                    Log.e(TAG, "Failed to save results. Code: " + response.code());
                }
            }
            @Override
            public void onFailure(Call<JsonObject> call, Throwable t) {
                Log.e(TAG, "Network error while saving results.", t);
            }
        });
    }

    private void launchResultActivity(String scoreLabel,
                                      int snoreCount, int normalTime, int warningTime, int dangerTime) {
        Intent intent = new Intent(SleepDetectionActivity.this, ResultActivity.class);
        intent.putExtra("userId", userId);
        intent.putExtra("snoreCount", snoreCount);
        intent.putExtra("normalCount", normalTime);
        intent.putExtra("warningCount", warningTime);
        intent.putExtra("dangerCount", dangerTime);
        intent.putExtra("scoreLabel", scoreLabel);
        startActivity(intent);
        finish();
    }

    // ===== SnoreDetector.Listener =====

    @Override
    public void onFrame(double rms, double peakHz, SnoreDetector.State state, boolean isSnoreFrame) {
        // Count snore events: a transition from non-snore to snore frame
        if (isSnoreFrame && !isCurrentlyOnSnoreFrame) {
            snoreEventCount++;
            isCurrentlyOnSnoreFrame = true;
            Log.d(TAG, "Snore Pulse " + snoreEventCount + " detected.");
        } else if (!isSnoreFrame) {
            isCurrentlyOnSnoreFrame = false;
        }
        // Accumulate time spent in each state
        switch (state) {
            case NORMAL: normalTimeSeconds += FRAME_DURATION_SECONDS; break;
            case WARNING: warningTimeSeconds += FRAME_DURATION_SECONDS; break;
            case DANGER: dangerTimeSeconds += FRAME_DURATION_SECONDS; break;
        }
        // Throttle UI updates
        long now = System.currentTimeMillis();
        if (now - lastUiUpdateTime > UI_UPDATE_INTERVAL_MS) {
            lastUiUpdateTime = now;
            this.latestRms = rms;
            this.latestPeakHz = peakHz;
            runOnUiThread(this::updateUiTextsOnly);
        }
    }

    private void updateUiTextsOnly() {
        if (!running) return;
        if (tvRms != null) tvRms.setText(String.format("RMS: %.1f", latestRms));
        if (tvFreq != null) tvFreq.setText(String.format("Frequency: %.0f Hz", latestPeakHz));
    }

    @Override
    public void onStateChanged(SnoreDetector.State newState) {
        // Update UI state
        runOnUiThread(() -> {
            this.latestState = newState;
            if (tvState != null) tvState.setText("State: " + newState.name());
            updateUiStateColor(newState);
        });
        // Execute vibration and alert logic in worker thread
        switch (newState) {
            case NORMAL:
                isCurrentlyOnSnoreFrame = false;
                vibrator.cancel();
                break;
            case WARNING:
                triggerVibration(WARN_VIBRATION_PATTERN, -1);
                break;
            case DANGER:
                triggerVibration(DANGER_VIBRATION_PATTERN, -1);
                sendSmsAlert();
                break;
        }
    }

    private void triggerVibration(long[] pattern, int repeat) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, repeat));
        } else {
            vibrator.vibrate(pattern, repeat);
        }
    }

    private void sendSmsAlert() {
        if (!dangerAlertTriggered && isApnea && caregiverPhone != null && !caregiverPhone.isEmpty()) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
                try {
                    SmsManager smsManager = SmsManager.getDefault();
                    String message = "[코골이 감지 앱] 긴급 알림: " +
                            "사용자(" + userId + ")에게 무호흡증이 의심되는 " +
                            "DANGER 상태가 감지되었습니다. 확인이 필요합니다.";
                    smsManager.sendTextMessage(caregiverPhone, null, message, null, null);
                    dangerAlertTriggered = true;
                    runOnUiThread(() -> Toast.makeText(this, getString(R.string.sms_alert_sent), Toast.LENGTH_LONG).show());
                    Log.w(TAG, "DANGER SMS Alert sent to: " + caregiverPhone);
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, getString(R.string.sms_alert_failed, e.getMessage()), Toast.LENGTH_SHORT).show());
                    Log.e(TAG, "SMS sending failed", e);
                }
            } else {
                runOnUiThread(() -> Toast.makeText(this, getString(R.string.sms_permission_denied), Toast.LENGTH_SHORT).show());
                Log.w(TAG, "Cannot send SMS alert, permission NOT granted.");
            }
        }
    }

    private void updateUiStateColor(SnoreDetector.State state) {
        if (rootLayout == null) return;
        int colorResId;
        switch (state) {
            case WARNING: colorResId = R.color.state_warning; break;
            case DANGER: colorResId = R.color.state_danger; break;
            default: colorResId = R.color.state_normal; break;
        }
        rootLayout.setBackgroundColor(ContextCompat.getColor(this, colorResId));
    }

    private boolean checkAndRequestPermissions() {
        String[] permissions = {
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.SEND_SMS
        };
        boolean audioGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean smsGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED;
        if (audioGranted && smsGranted) {
            return true;
        }
        Log.i(TAG, "Requesting permissions (Audio, SMS)...");
        ActivityCompat.requestPermissions(this, permissions, REQ_PERMISSIONS);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            boolean allGranted = true;
            for (int result : grantResults) {
                if (result != PackageManager.PERMISSION_GRANTED) {
                    allGranted = false;
                    break;
                }
            }
            if (allGranted) {
                Log.i(TAG, "All permissions granted.");
                startDetection();
            } else {
                Toast.makeText(this, "오디오 및 SMS 권한이 필요합니다.", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (running) {
            detector.stop();
            running = false;
        }
        vibrator.cancel();
    }
}