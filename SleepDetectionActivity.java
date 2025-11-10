package com.example.snoredetector;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Vibrator;
import android.telephony.SmsManager;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.example.snoredetector.utils.ApiClient;
import com.example.snoredetector.utils.ApiService;
import com.example.snoredetector.utils.SnoreDetector;
import com.google.gson.JsonObject;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * SleepDetectionActivity manages the real‑time audio processing and snore
 * detection.  It starts and stops the SnoreDetector, displays intermediate
 * metrics and state, stores results on the server, and triggers caregiver
 * alerts when dangerous snoring is detected for apnea patients.
 */
public class SleepDetectionActivity extends AppCompatActivity implements SnoreDetector.Listener {
    private static final int REQ_RECORD_AUDIO = 100;
    private static final int REQ_SMS = 101;
    private static final int REQ_CALL = 102;

    private int userId;
    private boolean isApnea;
    private String caregiverName;
    private String caregiverPhone;

    private TextView textState;
    private TextView textRMS;
    private TextView textFreq;
    private Button btnStart;
    private Button btnStop;

    private SnoreDetector snoreDetector;
    private boolean detecting = false;
    private boolean caregiverNotified = false;
    private ApiService apiService;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_sleep_detection);
        // Retrieve extras passed from login
        Intent intent = getIntent();
        userId = intent.getIntExtra("userId", -1);
        isApnea = intent.getBooleanExtra("isApnea", false);
        caregiverName = intent.getStringExtra("caregiverName");
        caregiverPhone = intent.getStringExtra("caregiverPhone");
        // Initialize UI elements
        textState = findViewById(R.id.textState);
        textRMS = findViewById(R.id.textRMS);
        textFreq = findViewById(R.id.textFreq);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        btnStart.setOnClickListener(v -> startDetection());
        btnStop.setOnClickListener(v -> stopDetection());
        btnStop.setEnabled(false);
        // Prepare API service and SnoreDetector
        apiService = ApiClient.getService();
        Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        snoreDetector = new SnoreDetector(vibrator, this);
    }

    /** Starts the snore detection after ensuring the RECORD_AUDIO permission. */
    private void startDetection() {
        if (detecting) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            return;
        }
        detecting = true;
        caregiverNotified = false;
        textState.setText("State: NORMAL");
        textRMS.setText("RMS: -");
        textFreq.setText("Frequency: -");
        btnStart.setEnabled(false);
        btnStop.setEnabled(true);
        snoreDetector.start();
    }

    /** Stops the snore detection and persists results to the server. */
    private void stopDetection() {
        if (!detecting) return;
        detecting = false;
        snoreDetector.stop();
        btnStart.setEnabled(true);
        btnStop.setEnabled(false);
        // Prepare JSON body to send to server
        JsonObject body = new JsonObject();
        body.addProperty("userId", userId);
        body.addProperty("snoreCount", snoreDetector.getSnoreCount());
        body.addProperty("normalCount", snoreDetector.getNormalCount());
        body.addProperty("warningCount", snoreDetector.getWarningCount());
        body.addProperty("dangerCount", snoreDetector.getDangerCount());
        body.addProperty("startTime", snoreDetector.getStartTimestamp());
        body.addProperty("endTime", snoreDetector.getEndTimestamp());
        apiService.saveResults(body).enqueue(new Callback<JsonObject>() {
            @Override
            public void onResponse(Call<JsonObject> call, Response<JsonObject> response) {
                // ignore response for now
            }
            @Override
            public void onFailure(Call<JsonObject> call, Throwable t) {
                t.printStackTrace();
            }
        });
        // Compute score classification
        int normal = snoreDetector.getNormalCount();
        int warning = snoreDetector.getWarningCount();
        int danger = snoreDetector.getDangerCount();
        int total = normal + warning + danger;
        String scoreLabel;
        if (total == 0) {
            scoreLabel = getString(R.string.good);
        } else {
            double dangerRatio = (double) danger / total;
            double warningRatio = (double) warning / total;
            if (dangerRatio < 0.1 && warningRatio < 0.2) {
                scoreLabel = getString(R.string.good);
            } else if (dangerRatio < 0.3) {
                scoreLabel = getString(R.string.average);
            } else {
                scoreLabel = getString(R.string.bad);
            }
        }
        // Launch result activity
        Intent resIntent = new Intent(SleepDetectionActivity.this, ResultActivity.class);
        resIntent.putExtra("snoreCount", snoreDetector.getSnoreCount());
        resIntent.putExtra("normalCount", normal);
        resIntent.putExtra("warningCount", warning);
        resIntent.putExtra("dangerCount", danger);
        resIntent.putExtra("scoreLabel", scoreLabel);
        startActivity(resIntent);
        finish();
    }

    /** Called on each frame of audio analysis.  Updates the UI. */
    @Override
    public void onFrame(SnoreDetector.State state, double rms, double freq) {
        runOnUiThread(() -> {
            textRMS.setText(String.format("RMS: %.0f", rms));
            textFreq.setText(String.format("Frequency: %.0f Hz", freq));
            textState.setText("State: " + state.name());
        });
    }

    /** Called when the detection state changes. */
    @Override
    public void onStateChanged(SnoreDetector.State newState) {
        runOnUiThread(() -> {
            if (isApnea && newState == SnoreDetector.State.DANGER && !caregiverNotified) {
                caregiverNotified = true;
                sendCaregiverAlert();
            }
        });
    }

    /** Sends an SMS and initiates a phone call to the caregiver. */
    private void sendCaregiverAlert() {
        if (caregiverPhone == null || caregiverPhone.isEmpty()) return;
        // Request SMS permission if needed
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.SEND_SMS}, REQ_SMS);
        } else {
            sendSmsInternal();
        }
        // Request CALL_PHONE permission
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CALL_PHONE}, REQ_CALL);
        } else {
            makePhoneCallInternal();
        }
    }

    private void sendSmsInternal() {
        try {
            String msg = "[SnoreApp] 위험 상태 감지: 사용자 " + (caregiverName != null ? caregiverName : "") + "가 코골이 위험 상태입니다.";
            SmsManager smsManager;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                smsManager = getSystemService(SmsManager.class);
            } else {
                smsManager = SmsManager.getDefault();
            }
            smsManager.sendTextMessage(caregiverPhone, null, msg, null, null);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void makePhoneCallInternal() {
        try {
            Intent intent = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + caregiverPhone));
            startActivity(intent);
        } catch (SecurityException se) {
            se.printStackTrace();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startDetection();
            } else {
                textState.setText("마이크 권한이 필요합니다.");
            }
        } else if (requestCode == REQ_SMS) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                sendSmsInternal();
            }
        } else if (requestCode == REQ_CALL) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                makePhoneCallInternal();
            }
        }
    }
}