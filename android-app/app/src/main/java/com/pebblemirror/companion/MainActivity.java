package com.pebblemirror.companion;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.pebblemirror.companion.capture.CaptureSource;
import com.pebblemirror.companion.inject.AccessibilityInjector;
import com.pebblemirror.companion.inject.ShizukuCompat;
import com.pebblemirror.companion.inject.ShellInjector;
import com.pebblemirror.companion.pebble.LegacyPebbleLink;

import rikka.shizuku.Shizuku;

public final class MainActivity extends AppCompatActivity implements MirrorController.Listener {
    private static final int REQ_PROJECTION = 100;
    private static final int REQ_NOTIFICATION = 101;
    private static final int REQ_SHIZUKU = 102;
    public static final String ACTION_START_FROM_TILE =
            "com.pebblemirror.companion.action.START_FROM_TILE";

    private MirrorController controller;
    private MirrorSettings settings;

    private TextView statusMirroring;
    private TextView statusWatch;
    private TextView statusInjector;
    private TextView statusCapture;
    private TextView statusHint;
    private MaterialButton startButton;
    private MaterialButton accessibilityButton;
    private MaterialButton shizukuButton;
    private MaterialButton writeSettingsButton;
    private MaterialButton overlaySettingsButton;

    private Spinner modeSpinner;
    private Spinner ditherSpinner;
    private Spinner fpsSpinner;
    private Spinner injectorSpinner;
    private Spinner captureSpinner;
    private SwitchCompat blindFallbackSwitch;
    private boolean updatingSpinners;

    private boolean pendingPermissionStart;

    private final Shizuku.OnRequestPermissionResultListener shizukuPermissionListener =
            (requestCode, grantResult) -> runOnUiThread(this::updateStatus);

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        MirrorController.init(this);
        controller = MirrorController.get();
        settings = controller.getSettings();
        controller.addListener(this);

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setTitle(R.string.title);

        statusMirroring = findViewById(R.id.status_mirroring);
        statusWatch = findViewById(R.id.status_watch);
        statusInjector = findViewById(R.id.status_injector);
        statusCapture = findViewById(R.id.status_capture);
        statusHint = findViewById(R.id.status_hint);
        startButton = findViewById(R.id.button_start_stop);
        accessibilityButton = findViewById(R.id.button_accessibility);
        shizukuButton = findViewById(R.id.button_shizuku);
        writeSettingsButton = findViewById(R.id.button_write_settings);
        overlaySettingsButton = findViewById(R.id.button_overlay_settings);

        modeSpinner = findViewById(R.id.spinner_mode);
        ditherSpinner = findViewById(R.id.spinner_dither);
        fpsSpinner = findViewById(R.id.spinner_fps);
        injectorSpinner = findViewById(R.id.spinner_injector);
        captureSpinner = findViewById(R.id.spinner_capture);
        blindFallbackSwitch = findViewById(R.id.switch_blind_fallback);

        setupSpinners();
        setupButtons();

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener);
        } catch (Throwable ignored) {
            // Shizuku is not installed or not running yet.
        }

        updateStatus();
        new Handler(Looper.getMainLooper()).postDelayed(this::updateStatus, 2000);
        handleStartFromTile(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleStartFromTile(intent);
    }

    private void handleStartFromTile(Intent intent) {
        if (intent == null || !ACTION_START_FROM_TILE.equals(intent.getAction())) {
            return;
        }
        intent.setAction(null);
        if (!controller.isMirroring()) {
            beginMirroring();
        }
    }

    private void setupSpinners() {
        updatingSpinners = true;
        modeSpinner.setAdapter(adapter(R.array.mode_labels));
        ditherSpinner.setAdapter(adapter(R.array.dither_labels));
        fpsSpinner.setAdapter(adapter(R.array.fps_labels));
        injectorSpinner.setAdapter(adapter(R.array.injector_labels));
        captureSpinner.setAdapter(adapter(R.array.capture_labels));

        modeSpinner.setSelection(settings.getMode() == 1 ? 1 : 0, false);
        ditherSpinner.setSelection(settings.getDither() == 1 ? 1 : 0, false);
        fpsSpinner.setSelection(fpsIndex(settings.getFps()), false);
        injectorSpinner.setSelection(settings.getInjector(), false);
        captureSpinner.setSelection(settings.getCapture(), false);
        blindFallbackSwitch.setChecked(settings.isBlindFallback());
        updatingSpinners = false;

        AdapterView.OnItemSelectedListener listener = new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (updatingSpinners) {
                    return;
                }
                applySettingsFromSpinners();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        };
        modeSpinner.setOnItemSelectedListener(listener);
        ditherSpinner.setOnItemSelectedListener(listener);
        fpsSpinner.setOnItemSelectedListener(listener);
        injectorSpinner.setOnItemSelectedListener(listener);
        captureSpinner.setOnItemSelectedListener(listener);

        blindFallbackSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingSpinners) {
                return;
            }
            applySettingsFromSpinners();
        });
    }

    private ArrayAdapter<CharSequence> adapter(int arrayRes) {
        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(
                this, arrayRes, android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }

    private void applySettingsFromSpinners() {
        int previousCapture = settings.getCapture();
        settings.setMode(modeSpinner.getSelectedItemPosition());
        settings.setDither(ditherSpinner.getSelectedItemPosition());
        settings.setFps(fpsForIndex(fpsSpinner.getSelectedItemPosition()));
        settings.setInjector(injectorSpinner.getSelectedItemPosition());
        settings.setCapture(captureSpinner.getSelectedItemPosition());
        settings.setBlindFallback(blindFallbackSwitch.isChecked());
        settings.save(this);
        if (settings.getInjector() == MirrorSettings.INJECTOR_ROOT) {
            // Ask for root only when the user explicitly selects it.
            ShellInjector.resetRootDetection();
            ShellInjector.detectRootAsync();
            new Handler(Looper.getMainLooper()).postDelayed(this::updateStatus, 2000);
        }
        if (previousCapture != settings.getCapture() && controller.isMirroring()) {
            Toast.makeText(this, R.string.capture_changed_restart,
                    Toast.LENGTH_SHORT).show();
        }
        controller.setSettings(settings);
        updateStatus();
    }

    private static int fpsIndex(int fps) {
        if (fps >= 15) {
            return 6;
        }
        if (fps >= 10) {
            return 5;
        }
        if (fps >= 8) {
            return 4;
        }
        if (fps >= 5) {
            return 3;
        }
        if (fps >= 3) {
            return 2;
        }
        if (fps >= 2) {
            return 1;
        }
        return 0;
    }

    private static int fpsForIndex(int index) {
        switch (index) {
            case 1:
                return 2;
            case 2:
                return 3;
            case 3:
                return 5;
            case 4:
                return 8;
            case 5:
                return 10;
            case 6:
                return 15;
            case 0:
            default:
                return 1;
        }
    }

    private void setupButtons() {
        startButton.setOnClickListener(v -> {
            if (controller.isMirroring()) {
                MirrorService.stop(this);
                updateStatus();
            } else {
                beginMirroring();
            }
        });

        accessibilityButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Throwable t) {
                Toast.makeText(this, R.string.accessibility_settings, Toast.LENGTH_LONG).show();
            }
        });

        shizukuButton.setOnClickListener(v -> {
            if (!ShizukuCompat.isBinderAlive()) {
                Toast.makeText(this, R.string.shizuku_not_running, Toast.LENGTH_LONG).show();
                ShizukuCompat.openManager(this);
                return;
            }
            if (ShizukuCompat.hasPermission()) {
                Toast.makeText(this, R.string.shizuku_authorized, Toast.LENGTH_SHORT).show();
                return;
            }
            ShizukuCompat.requestPermission(REQ_SHIZUKU);
            Toast.makeText(this, R.string.shizuku_permission, Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.button_test_tap).setOnClickListener(v -> {
            if (!controller.isMirroring()) {
                Toast.makeText(this, R.string.need_mirroring, Toast.LENGTH_SHORT).show();
                return;
            }
            controller.injectTestTap();
            Toast.makeText(this, R.string.test_tap_sent, Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.button_open_watchapp).setOnClickListener(v -> {
            LegacyPebbleLink.launchWatchapp(this, MirrorController.WATCHAPP_UUID);
            Toast.makeText(this, R.string.watchapp_launch_sent, Toast.LENGTH_SHORT).show();
        });

        writeSettingsButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                } catch (Throwable ignored) {
                    Toast.makeText(this, R.string.allow_write_settings,
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        overlaySettingsButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                } catch (Throwable ignored) {
                    Toast.makeText(this, R.string.allow_overlay,
                            Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private void beginMirroring() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            pendingPermissionStart = true;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATION);
            return;
        }
        startCaptureAccordingToSettings();
    }

    /** Start the capture source configured in the settings. */
    private void startCaptureAccordingToSettings() {
        int captureMode = settings.getCapture();
        if (captureMode == MirrorSettings.CAPTURE_BLIND) {
            MirrorService.startCapture(this, MirrorSettings.CAPTURE_BLIND);
            Toast.makeText(this, R.string.capture_started_blind, Toast.LENGTH_LONG).show();
            return;
        }
        if (captureMode == MirrorSettings.CAPTURE_SHIZUKU) {
            if (!ShizukuCompat.isAvailable()) {
                if (settings.isBlindFallback()) {
                    // Blind fallback is enabled: skip a doomed Shizuku attempt.
                    MirrorService.startCapture(this, MirrorSettings.CAPTURE_BLIND);
                    Toast.makeText(this, R.string.shizuku_capture_unavailable_fallback,
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, R.string.shizuku_capture_requires,
                            Toast.LENGTH_LONG).show();
                }
                return;
            }
            MirrorService.startCapture(this, MirrorSettings.CAPTURE_SHIZUKU);
            Toast.makeText(this, R.string.capture_started_shizuku, Toast.LENGTH_SHORT).show();
            return;
        }
        if (captureMode == MirrorSettings.CAPTURE_AUTO && ShizukuCompat.isAvailable()) {
            // Highest frame rate path: the Shizuku H.264 video stream needs no
            // MediaProjection consent dialog.
            MirrorService.startCapture(this, MirrorSettings.CAPTURE_AUTO);
            Toast.makeText(this, R.string.capture_started_shizuku, Toast.LENGTH_SHORT).show();
            return;
        }
        // PROJECTION, or AUTO without Shizuku, need the system capture consent.
        launchProjectionConsent();
    }

    private void launchProjectionConsent() {
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            Intent intent;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ otherwise defaults to the "single app" picker on
                // some OEM builds, which cannot mirror the whole screen.
                intent = manager.createScreenCaptureIntent(
                        MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                intent = manager.createScreenCaptureIntent();
            }
            startActivityForResult(intent, REQ_PROJECTION);
        } catch (Throwable t) {
            Toast.makeText(this,
                    getString(R.string.projection_consent_failed, t.getMessage()),
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATION) {
            if (pendingPermissionStart) {
                pendingPermissionStart = false;
                startCaptureAccordingToSettings();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                MirrorService.startProjection(this, resultCode, data, settings.getCapture());
                Toast.makeText(this, R.string.projection_started, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.projection_denied, Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }

    @Override
    protected void onDestroy() {
        controller.removeListener(this);
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onMirrorStateChanged() {
        runOnUiThread(this::updateStatus);
    }

    private void updateStatus() {
        if (isFinishing()) {
            return;
        }
        updatingSpinners = true;
        if (modeSpinner.getSelectedItemPosition() != settings.getMode()) {
            modeSpinner.setSelection(settings.getMode(), false);
        }
        if (captureSpinner.getSelectedItemPosition() != settings.getCapture()) {
            captureSpinner.setSelection(settings.getCapture(), false);
        }
        if (blindFallbackSwitch.isChecked() != settings.isBlindFallback()) {
            blindFallbackSwitch.setChecked(settings.isBlindFallback());
        }
        updatingSpinners = false;

        boolean canWriteSettings = ScreenTimeoutManager.canWrite(this);
        if (writeSettingsButton != null) {
            writeSettingsButton.setVisibility(canWriteSettings ? View.GONE : View.VISIBLE);
        }
        boolean canShowOverlay = TouchOverlayController.canShow(this);
        if (overlaySettingsButton != null) {
            overlaySettingsButton.setVisibility(canShowOverlay ? View.GONE : View.VISIBLE);
        }
        if (canShowOverlay && controller.isMirroring()) {
            TouchOverlayController.start(this);
        }

        statusMirroring.setText(controller.isMirroring()
                ? R.string.status_mirroring_on : R.string.status_mirroring_off);
        statusWatch.setText(controller.isWatchOpen()
                ? R.string.status_watch_open : R.string.status_watch_waiting);
        statusInjector.setText(getString(R.string.status_injector,
                controller.getInjectorDescription()));
        statusCapture.setText(getString(R.string.status_capture, describeCapture()));

        if (!canWriteSettings && controller.isMirroring()) {
            statusHint.setText(R.string.keep_awake_denied);
        } else if (!canShowOverlay && controller.isMirroring()) {
            statusHint.setText(R.string.touch_overlay_denied);
        } else {
            String detail = controller.getStatusText();
            statusHint.setText(detail == null || detail.isEmpty()
                    ? getString(R.string.status_hint) : detail);
        }
        if (controller.isMirroring()) {
            startButton.setText(R.string.stop_mirroring);
        } else if (settings.getCapture() == MirrorSettings.CAPTURE_BLIND) {
            startButton.setText(R.string.start_blind);
        } else {
            startButton.setText(R.string.start_mirroring);
        }

        accessibilityButton.setText(AccessibilityInjector.isServiceAvailable()
                ? R.string.accessibility_enabled : R.string.enable_accessibility);
        shizukuButton.setText(ShizukuCompat.hasPermission()
                ? R.string.shizuku_authorized : R.string.grant_shizuku);
    }

    /** Localized description of the configured or currently active screen source. */
    private String describeCapture() {
        String active = null;
        if (controller.isMirroring()) {
            int kind = controller.getCaptureKind();
            if (kind == CaptureSource.KIND_MEDIA_PROJECTION) {
                active = getString(R.string.capture_desc_projection);
            } else if (kind == CaptureSource.KIND_SHIZUKU_VIDEO) {
                active = getString(R.string.capture_desc_shizuku);
            } else if (kind == CaptureSource.KIND_SHIZUKU) {
                active = getString(R.string.capture_desc_shizuku_screenshot);
            } else if (kind == CaptureSource.KIND_BLIND) {
                active = getString(R.string.capture_desc_blind);
            }
        }
        if (active == null) {
            switch (settings.getCapture()) {
                case MirrorSettings.CAPTURE_PROJECTION:
                    active = getString(R.string.capture_desc_projection);
                    break;
                case MirrorSettings.CAPTURE_SHIZUKU:
                    active = getString(R.string.capture_desc_shizuku);
                    break;
                case MirrorSettings.CAPTURE_BLIND:
                    active = getString(R.string.capture_desc_blind);
                    break;
                case MirrorSettings.CAPTURE_AUTO:
                default:
                    active = getString(R.string.capture_desc_auto);
                    break;
            }
            if (settings.getCapture() == MirrorSettings.CAPTURE_AUTO) {
                return active;
            }
        }
        if (active == null) {
            active = getString(R.string.capture_desc_auto);
        }
        if (controller.isMirroring()
                && settings.getCapture() == MirrorSettings.CAPTURE_AUTO
                && controller.getCaptureKind() != -1) {
            return getString(R.string.capture_desc_auto_active, active);
        }
        return active;
    }
}
