package ru.tyuiu.rasp;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/** Native QR attendance scanner with pre-warmed TIU SSO session and direct journal confirmation. */
public final class AttendanceQrActivity extends Activity {
    private static final int CAMERA_PERMISSION = 201;
    private static final int ZOOM_SLIDER_STEPS = 100;
    private static final float MAX_SLIDER_ZOOM = 10.0f;
    private static final int AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG
            | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.forLanguageTag("ru"));

    private ThemePalette palette;
    private CredentialVault vault;
    private RecordBookAccess access;
    private final TiuAttendance.Session session = new TiuAttendance.Session();
    private final ExecutorService network = Executors.newSingleThreadExecutor(r -> new Thread(r, "tiu-attendance"));
    private final QrDecoder decoder = new QrDecoder();
    private final AtomicBoolean decodingBusy = new AtomicBoolean(false);

    private boolean resumed;
    private boolean secureScreen;
    private boolean cameraDeniedPermanently;
    private CancellationSignal authPrompt;
    private Runnable whenResumed;
    private long resumeBefore;

    private Future<?> activeTask;
    private boolean warmingUp;
    private long taskGeneration;
    private volatile boolean scanPaused;
    private String lastHintText = "";
    private long lastHintAt;
    private URI pendingExternalQr;
    private URI lastSubmittedQr;
    private TiuAttendance.Result lastResult;
    private long lastResultAt;
    private String sessionState = "";
    private boolean sessionError;
    private ConnectivityManager.NetworkCallback networkCallback;
    private boolean networkCallbackRegistered;
    private long lastAutoReconnectAt;

    // UI references when scanner layout is active
    private TextView sessionPill;
    private LinearLayout zoomContainer;
    private TextView zoomValueLabel;
    private TextView zoomMaxLabel;
    private SeekBar zoomSlider;
    private boolean updatingSlider;
    private TextView torchButton;
    private TextureView previewView;
    private ProgressBar busyBar;
    private TextView resultTitle;
    private TextView resultDetails;
    private Button rescanButton;
    private Button openBrowserButton;

    // Camera2 state
    private final Object cameraLock = new Object();
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private CaptureRequest.Builder previewRequest;
    private Size previewSize;
    private int sensorOrientation = 90;
    private boolean flashSupported;
    private boolean torchOn;
    private float minZoom = 1f;
    private float maxZoom = 1f;
    private float currentZoom = 1f;
    private boolean cameraOpening;
    private String selectedCameraId;
    private String mainCameraId;
    private String teleCameraId;
    private float teleOpticalFactor = 2.0f;
    private boolean usingTeleCamera;
    private TextView lensChip;

    static Intent intent(Context context) {
        return new Intent(context, AttendanceQrActivity.class);
    }

    @Override protected void onCreate(Bundle state) {
        palette = ThemePalette.resolve(this, new ScheduleStore(this).theme());
        if (palette.light()) setTheme(R.style.AppThemeLight);
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setDecorFitsSystemWindows(false);
        vault = new CredentialVault(this);
        access = new RecordBookAccess(this);
        captureIncomingQr(getIntent());
        renderCurrentState();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (captureIncomingQr(intent) && resumed && access.enabled() && deviceSecure() && !deviceLocked()) {
            submitPendingExternalQr();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        registerNetworkWatch();
        Runnable pending = whenResumed;
        whenResumed = null;
        if (pending != null && SystemClock.elapsedRealtime() <= resumeBefore && !deviceLocked()) {
            pending.run();
            return;
        }
        if (secureScreen != deviceSecure() || (previewView == null && readyForScanner())) {
            renderCurrentState();
        }
        if (deviceSecure() && !deviceLocked() && access.enabled()) {
            if (pendingExternalQr != null) {
                submitPendingExternalQr();
            } else if (!session.isSignedIn() && (activeTask == null || warmingUp)) {
                startWarmUp(false);
            }
            if (previewView != null && hasCameraPermission() && !scanPaused) {
                startCameraIfReady();
            }
        }
    }

    @Override protected void onPause() {
        resumed = false;
        unregisterNetworkWatch();
        if (warmingUp) cancelNetworkTask();
        stopCamera();
        super.onPause();
    }

    @Override protected void onDestroy() {
        var prompt = authPrompt;
        authPrompt = null;
        whenResumed = null;
        if (prompt != null) prompt.cancel();
        unregisterNetworkWatch();
        cancelNetworkTask();
        stopCamera();
        network.shutdownNow();
        session.close();
        super.onDestroy();
    }

    private void registerNetworkWatch() {
        if (networkCallbackRegistered) return;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network net) {
                scheduleAutoReconnect();
            }

            @Override public void onCapabilitiesChanged(Network net, android.net.NetworkCapabilities caps) {
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    scheduleAutoReconnect();
                }
            }
        };
        try {
            cm.registerDefaultNetworkCallback(networkCallback);
            networkCallbackRegistered = true;
        } catch (RuntimeException ignored) {}
    }

    private void unregisterNetworkWatch() {
        if (!networkCallbackRegistered || networkCallback == null) return;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (RuntimeException ignored) {}
        }
        networkCallbackRegistered = false;
        networkCallback = null;
    }

    private void scheduleAutoReconnect() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastAutoReconnectAt < 1_500) return;
        lastAutoReconnectAt = now;
        runOnUiThread(() -> {
            if (!resumed || isFinishing() || isDestroyed() || deviceLocked() || !access.enabled()) return;
            if (!session.isSignedIn() && (activeTask == null || sessionError)) {
                startWarmUp(true);
            }
        });
    }

    private boolean captureIncomingQr(Intent intent) {
        if (intent == null) return false;
        Uri data = intent.getData();
        if (data == null) return false;
        URI parsed = TiuAttendance.parseConfirmUrl(data.toString());
        if (parsed == null) return false;
        pendingExternalQr = parsed;
        return true;
    }

    private boolean deviceSecure() { return getSystemService(KeyguardManager.class).isDeviceSecure(); }
    private boolean deviceLocked() { return getSystemService(KeyguardManager.class).isDeviceLocked(); }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean readyForScanner() {
        return deviceSecure() && access.enabled() && (hasCameraPermission() || pendingExternalQr != null);
    }

    private void renderCurrentState() {
        secureScreen = deviceSecure();
        previewView = null;
        sessionPill = null;
        zoomContainer = null;
        zoomValueLabel = null;
        zoomMaxLabel = null;
        zoomSlider = null;
        torchButton = null;
        lensChip = null;
        busyBar = null;
        resultTitle = null;
        resultDetails = null;
        rescanButton = null;
        openBrowserButton = null;

        if (!secureScreen || !access.enabled()) {
            stopCamera();
            renderOnboarding();
            return;
        }
        if (!hasCameraPermission() && pendingExternalQr == null) {
            stopCamera();
            renderCameraPermission();
            return;
        }
        renderScanner();
    }

    private void renderOnboarding() {
        var panel = page();
        String message;
        if (!secureScreen) {
            message = "Для автоматического входа в журнал ТИУ нужна блокировка экрана Android.";
        } else if (vault.exists()) {
            message = "Подтверди один раз, чтобы приложение могло автоматически входить в журнал посещаемости ТИУ на разблокированном телефоне.";
        } else {
            message = "Сохрани логин и пароль ТИУ в хранилище, чтобы отмечать посещаемость по QR прямо в приложении.";
        }
        add(panel, text(message, 15, palette.muted), 0);
        if (!secureScreen) {
            add(panel, action("Настройки блокировки", true,
                    () -> startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS))), 12);
        } else if (vault.exists()) {
            add(panel, action("Включить автологин ТИУ", true, this::unlockAccess), 12);
        } else {
            add(panel, action("Сохранить логин и пароль", true, this::openVault), 12);
        }
    }

    private void renderCameraPermission() {
        var panel = page();
        add(panel, text("Нужен доступ к камере для сканирования QR-кода посещаемости.", 15, palette.muted), 0);
        if (cameraDeniedPermanently) {
            add(panel, action("Открыть настройки приложения", true, this::openAppSettings), 12);
        } else {
            add(panel, action("Разрешить камеру", true, () ->
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION)), 12);
        }
        if (resumed && !deviceLocked() && access.enabled() && !session.isSignedIn() && activeTask == null) {
            startWarmUp(false);
        }
    }

    private void renderScanner() {
        var panel = page();

        sessionPill = text(sessionState.isBlank() ? "Подключение к journal.tyuiu.ru…" : sessionState, 13,
                session.isSignedIn() ? palette.accent : palette.muted);
        sessionPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        sessionPill.setPadding(dp(12), dp(8), dp(12), dp(8));
        sessionPill.setBackground(shape(palette.background, 12));
        sessionPill.setOnClickListener(v -> startWarmUp(true));
        add(panel, sessionPill, 0);

        if (hasCameraPermission()) {
            var cameraFrame = new FrameLayout(this);
            cameraFrame.setBackground(shape(0xff000000, 18));
            cameraFrame.setClipToOutline(true);
            cameraFrame.setOutlineProvider(ViewOutlineProvider.BACKGROUND);

            previewView = new TextureView(this);
            previewView.setSurfaceTextureListener(surfaceListener);
            var scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    if (effectiveMaxZoom() <= minZoom + 0.05f) return false;
                    setZoom(currentZoom * detector.getScaleFactor(), true);
                    return true;
                }
            });
            previewView.setOnTouchListener((v, event) -> {
                scaleDetector.onTouchEvent(event);
                return true;
            });
            cameraFrame.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

            var overlay = new ViewfinderOverlay(this, palette.accent);
            cameraFrame.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

            torchButton = overlayChip("Фонарик", false, this::toggleTorch);
            torchButton.setVisibility(View.GONE);
            var torchParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
            torchParams.setMargins(dp(10), dp(10), dp(10), dp(10));
            cameraFrame.addView(torchButton, torchParams);

            lensChip = overlayChip("Телик 2×", false, this::toggleTeleLens);
            lensChip.setVisibility(View.GONE);
            var lensParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
            lensParams.setMargins(dp(10), dp(10), dp(10), dp(10));
            cameraFrame.addView(lensChip, lensParams);

            int screenH = getResources().getDisplayMetrics().heightPixels;
            int viewportHeight = Math.min(dp(400), Math.max(dp(280), (int) (screenH * 0.44f)));
            var frameParams = new LinearLayout.LayoutParams(-1, viewportHeight);
            frameParams.topMargin = dp(10);
            panel.addView(cameraFrame, frameParams);

            zoomContainer = new LinearLayout(this);
            zoomContainer.setOrientation(LinearLayout.HORIZONTAL);
            zoomContainer.setGravity(Gravity.CENTER_VERTICAL);
            zoomContainer.setPadding(dp(10), dp(6), dp(10), dp(6));
            zoomContainer.setBackground(shape(palette.background, 14));
            zoomContainer.setVisibility(View.GONE);

            zoomValueLabel = text("1.0×", 14, palette.accent);
            zoomValueLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            zoomValueLabel.setFontFeatureSettings("'tnum'");
            zoomValueLabel.setMinWidth(dp(44));
            zoomValueLabel.setGravity(Gravity.CENTER);
            zoomValueLabel.setContentDescription("Переключить 1x и 2x");
            zoomValueLabel.setOnClickListener(v -> {
                float target = currentZoom < 1.8f && effectiveMaxZoom() >= 2.0f ? 2.0f : minZoom;
                setZoom(target, true);
            });
            zoomContainer.addView(zoomValueLabel, new LinearLayout.LayoutParams(-2, -2));

            zoomSlider = new SeekBar(this);
            zoomSlider.setMax(ZOOM_SLIDER_STEPS);
            zoomSlider.setProgressTintList(ColorStateList.valueOf(palette.accent));
            zoomSlider.setThumbTintList(ColorStateList.valueOf(palette.accent));
            zoomSlider.setProgressBackgroundTintList(ColorStateList.valueOf(palette.control));
            zoomSlider.setContentDescription("Приближение камеры");
            zoomSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (updatingSlider || !fromUser) return;
                    float target = sliderProgressToZoom(progress);
                    setZoom(target, false);
                }

                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
            var sliderParams = new LinearLayout.LayoutParams(0, -2, 1);
            sliderParams.setMarginStart(dp(6));
            sliderParams.setMarginEnd(dp(6));
            zoomContainer.addView(zoomSlider, sliderParams);

            zoomMaxLabel = text("10×", 12, palette.muted);
            zoomMaxLabel.setFontFeatureSettings("'tnum'");
            zoomContainer.addView(zoomMaxLabel, new LinearLayout.LayoutParams(-2, -2));

            add(panel, zoomContainer, 10);
        }

        busyBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        busyBar.setIndeterminate(true);
        busyBar.setVisibility(View.GONE);
        add(panel, busyBar, 10);

        resultTitle = text("", 18, palette.text);
        resultTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        resultTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        resultTitle.setVisibility(View.GONE);
        add(panel, resultTitle, 10);

        resultDetails = text("", 14, palette.muted);
        resultDetails.setVisibility(View.GONE);
        add(panel, resultDetails, 5);

        rescanButton = action("Сканировать ещё раз", true, this::resumeScanning);
        rescanButton.setVisibility(View.GONE);
        add(panel, rescanButton, 12);

        openBrowserButton = action("Открыть ссылку в браузере", false, () -> {
            URI target = lastSubmittedQr != null ? lastSubmittedQr : URI.create(TiuAttendance.HOME);
            TiuServices.openBrowser(this, target.toString());
        });
        openBrowserButton.setVisibility(View.GONE);
        add(panel, openBrowserButton, 8);

        if (lastResult != null) {
            applyResultUi(lastResult, lastResultAt);
        }
    }

    private void unlockAccess() {
        if (!resumed || authPrompt != null || !deviceSecure() || isFinishing() || !vault.exists()) return;
        try {
            var request = vault.readRequest();
            var signal = new CancellationSignal();
            authPrompt = signal;
            var prompt = new BiometricPrompt.Builder(this)
                    .setTitle("Включить автологин ТИУ")
                    .setAllowedAuthenticators(AUTHENTICATORS)
                    .build();
            prompt.authenticate(new BiometricPrompt.CryptoObject(request.cipher()), signal, getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            if (authPrompt != signal) return;
                            authPrompt = null;
                            var crypto = result.getCryptoObject();
                            if (crypto == null || crypto.getCipher() == null) {
                                toast("Android не подтвердил ключ хранилища");
                                return;
                            }
                            runWhenVisible(() -> {
                                try {
                                    var entry = vault.read(request, crypto.getCipher());
                                    access.enable(entry);
                                    renderCurrentState();
                                    if (pendingExternalQr != null) submitPendingExternalQr();
                                    else startWarmUp(false);
                                } catch (Exception failure) {
                                    toast("Не удалось открыть сохранённую запись");
                                }
                            });
                        }

                        @Override public void onAuthenticationError(int code, CharSequence message) {
                            if (authPrompt != signal) return;
                            authPrompt = null;
                            if (code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                                    && code != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) {
                                toast(message.toString());
                            }
                        }
                    });
        } catch (Exception unavailable) {
            authPrompt = null;
            toast("Подтверждение Android недоступно");
        }
    }

    private void runWhenVisible(Runnable work) {
        if (isFinishing() || isDestroyed()) return;
        if (resumed && !deviceLocked()) work.run();
        else {
            whenResumed = work;
            resumeBefore = SystemClock.elapsedRealtime() + 5_000;
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            cameraDeniedPermanently = false;
            renderCurrentState();
            if (resumed && access.enabled()) {
                if (!session.isSignedIn()) startWarmUp(false);
                startCameraIfReady();
            }
        } else {
            cameraDeniedPermanently = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA);
            renderCurrentState();
        }
    }

    private void startWarmUp(boolean resetSession) {
        if (!access.enabled() || deviceLocked()) return;
        cancelNetworkTask();
        if (resetSession) session.close();
        long gen = ++taskGeneration;
        long ticket = access.generation();
        warmingUp = true;
        updateSessionPill("Подключение к journal.tyuiu.ru…", false);
        activeTask = network.submit(() -> {
            try {
                CredentialVault.Entry entry = access.entry(ticket);
                session.warmUp(entry);
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    warmingUp = false;
                    updateSessionPill("Сессия ТИУ готова", false);
                });
            } catch (TiuRecordBook.InteractiveLogin loginFailed) {
                Log.w("TiuAttendance", "Warmup login rejected");
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    warmingUp = false;
                    updateSessionPill("ТИУ не принял вход · проверь логин и пароль", true);
                });
            } catch (GeneralSecurityException locked) {
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    warmingUp = false;
                    updateSessionPill("Доступ к хранилищу закрыт · нажми для повтора", true);
                });
            } catch (IOException offline) {
                Log.w("TiuAttendance", "Warmup network failure: " + offline.getClass().getSimpleName());
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    warmingUp = false;
                    updateSessionPill("Нет связи с ТИУ · нажми, чтобы обновить ↻", true);
                });
            }
        });
    }

    private void submitPendingExternalQr() {
        URI target = pendingExternalQr;
        pendingExternalQr = null;
        if (target != null) submitQrUrl(target);
    }

    private void submitQrUrl(URI qrUrl) {
        if (!access.enabled() || deviceLocked()) return;
        scanPaused = true;
        lastSubmittedQr = qrUrl;
        lastResult = null;
        cancelNetworkTask();
        long gen = ++taskGeneration;
        long ticket = access.generation();
        warmingUp = false;

        if (busyBar != null) busyBar.setVisibility(View.VISIBLE);
        if (resultTitle != null) {
            resultTitle.setTextColor(palette.text);
            resultTitle.setText("Отмечаем посещение…");
            resultTitle.setVisibility(View.VISIBLE);
        }
        if (resultDetails != null) {
            resultDetails.setText("");
            resultDetails.setVisibility(View.GONE);
        }
        if (rescanButton != null) rescanButton.setVisibility(View.GONE);
        if (openBrowserButton != null) openBrowserButton.setVisibility(View.GONE);

        activeTask = network.submit(() -> {
            try {
                CredentialVault.Entry entry = access.entry(ticket);
                TiuAttendance.Result result = session.confirm(qrUrl, entry);
                long now = System.currentTimeMillis();
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    lastResult = result;
                    lastResultAt = now;
                    AttendanceHistory.record(AttendanceQrActivity.this, result, now);
                    updateSessionPill("Сессия ТИУ готова", false);
                    applyResultUi(result, now);
                });
            } catch (TiuRecordBook.InteractiveLogin loginFailed) {
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    updateSessionPill("ТИУ не принял вход", true);
                    showFailureUi("ТИУ не принял вход",
                            "Проверь логин и пароль в хранилище или попробуй открыть ссылку в браузере.");
                });
            } catch (GeneralSecurityException locked) {
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    showFailureUi("Доступ к хранилищу закрыт",
                            "Разблокируй телефон и попробуй снова.");
                });
            } catch (IOException networkError) {
                Log.w("TiuAttendance", "Confirm network failure: " + networkError.getClass().getSimpleName());
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    updateSessionPill("Нет связи с ТИУ · нажми, чтобы обновить ↻", true);
                    showFailureUi("Не удалось подключиться к ТИУ",
                            "Проверь сеть или российский VPN, затем повтори скан.");
                });
            } catch (RuntimeException invalid) {
                runOnUiThread(() -> {
                    if (gen != taskGeneration || isFinishing() || isDestroyed()) return;
                    activeTask = null;
                    showFailureUi("Не удалось обработать QR-код",
                            invalid.getMessage() == null ? "Попробуй отсканировать ещё раз." : invalid.getMessage());
                });
            }
        });
    }

    private void applyResultUi(TiuAttendance.Result result, long timestamp) {
        if (busyBar != null) busyBar.setVisibility(View.GONE);
        String time = TIME_FORMAT.format(Instant.ofEpochMilli(timestamp).atZone(Schedule.ZONE));
        boolean positive = result.status() == TiuAttendance.Status.CONFIRMED
                || result.status() == TiuAttendance.Status.ALREADY;
        if (resultTitle != null) {
            resultTitle.setTextColor(positive ? palette.accent : palette.text);
            resultTitle.setText(getString(R.string.qr_result_heading, result.title(), time));
            resultTitle.setVisibility(View.VISIBLE);
        }
        if (resultDetails != null) {
            String details = result.details();
            resultDetails.setText(details);
            resultDetails.setVisibility(details.isBlank() ? View.GONE : View.VISIBLE);
        }
        if (rescanButton != null) {
            rescanButton.setText(hasCameraPermission() ? "Сканировать ещё раз" : "Открыть сканер");
            rescanButton.setVisibility(View.VISIBLE);
        }
        if (openBrowserButton != null) {
            openBrowserButton.setVisibility(positive ? View.GONE : View.VISIBLE);
        }
    }

    private void showFailureUi(String title, String details) {
        if (busyBar != null) busyBar.setVisibility(View.GONE);
        if (resultTitle != null) {
            resultTitle.setTextColor(palette.text);
            resultTitle.setText(title);
            resultTitle.setVisibility(View.VISIBLE);
        }
        if (resultDetails != null) {
            resultDetails.setText(details);
            resultDetails.setVisibility(details.isBlank() ? View.GONE : View.VISIBLE);
        }
        if (rescanButton != null) {
            rescanButton.setText(hasCameraPermission() ? "Сканировать ещё раз" : "Открыть сканер");
            rescanButton.setVisibility(View.VISIBLE);
        }
        if (openBrowserButton != null) openBrowserButton.setVisibility(View.VISIBLE);
    }

    private void resumeScanning() {
        lastResult = null;
        scanPaused = false;
        if (!hasCameraPermission()) {
            renderCurrentState();
            return;
        }
        if (resultTitle != null) resultTitle.setVisibility(View.GONE);
        if (resultDetails != null) resultDetails.setVisibility(View.GONE);
        if (rescanButton != null) rescanButton.setVisibility(View.GONE);
        if (openBrowserButton != null) openBrowserButton.setVisibility(View.GONE);
        if (!session.isSignedIn() && activeTask == null) startWarmUp(false);
        startCameraIfReady();
    }

    private void updateSessionPill(String message, boolean error) {
        sessionState = message;
        sessionError = error;
        if (sessionPill == null) return;
        sessionPill.setText(message);
        sessionPill.setTextColor(session.isSignedIn() && !error ? palette.accent : palette.muted);
    }

    private void cancelNetworkTask() {
        taskGeneration++;
        warmingUp = false;
        Future<?> task = activeTask;
        activeTask = null;
        if (task != null) task.cancel(true);
    }

    // ---- Camera2 management ----

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            startCameraIfReady();
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            configureTransform(width, height);
        }

        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            stopCamera();
            return true;
        }

        @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
    };

    private void startCameraIfReady() {
        if (!resumed || previewView == null || !previewView.isAvailable() || !hasCameraPermission()) return;
        synchronized (cameraLock) {
            if (cameraDevice != null || cameraOpening) return;
            cameraOpening = true;
        }
        CameraManager manager = getSystemService(CameraManager.class);
        if (manager == null) {
            synchronized (cameraLock) { cameraOpening = false; }
            return;
        }
        try {
            discoverCameras(manager);
            String selected = usingTeleCamera && teleCameraId != null ? teleCameraId : selectedCameraId;
            if (selected == null) {
                synchronized (cameraLock) { cameraOpening = false; }
                showFailureUi("Камера недоступна", "На устройстве не найдена основная камера.");
                return;
            }
            CameraCharacteristics info = manager.getCameraCharacteristics(selected);
            Integer orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 90 : orientation;
            Boolean hasFlash = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            flashSupported = Boolean.TRUE.equals(hasFlash);
            Range<Float> zoomRange = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zoomRange != null) {
                minZoom = Math.max(1f, zoomRange.getLower());
                maxZoom = Math.max(minZoom, zoomRange.getUpper());
            } else {
                minZoom = 1f;
                maxZoom = 1f;
            }
            currentZoom = Math.min(Math.max(currentZoom, minZoom), effectiveMaxZoom());
            Log.i("TiuAttendance", "Opening camera " + selected + " tele=" + usingTeleCamera
                    + " zoom=[" + minZoom + ".." + maxZoom + "] (teleId=" + teleCameraId + ")");

            StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                synchronized (cameraLock) { cameraOpening = false; }
                return;
            }
            previewSize = pickBestSize(map.getOutputSizes(SurfaceTexture.class), 1280, 960);
            Size analysisSize = pickBestSize(map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888), 1280, 720);

            startCameraThread();
            imageReader = ImageReader.newInstance(analysisSize.getWidth(), analysisSize.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(this::onFrameAvailable, cameraHandler);

            runOnUiThread(() -> {
                if (previewView != null) configureTransform(previewView.getWidth(), previewView.getHeight());
                populateCameraControls();
            });

            manager.openCamera(selected, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    synchronized (cameraLock) {
                        cameraOpening = false;
                        if (!resumed || previewView == null || !previewView.isAvailable()) {
                            camera.close();
                            return;
                        }
                        cameraDevice = camera;
                    }
                    createCaptureSession(camera);
                }

                @Override public void onDisconnected(CameraDevice camera) {
                    synchronized (cameraLock) {
                        cameraOpening = false;
                        if (cameraDevice == camera) cameraDevice = null;
                    }
                    camera.close();
                }

                @Override public void onError(CameraDevice camera, int error) {
                    synchronized (cameraLock) {
                        cameraOpening = false;
                        if (cameraDevice == camera) cameraDevice = null;
                    }
                    camera.close();
                    if (mainCameraId != null && !selected.equals(mainCameraId)) {
                        Log.w("TiuAttendance", "Camera " + selected + " failed (" + error + "), falling back to " + mainCameraId);
                        selectedCameraId = mainCameraId;
                        usingTeleCamera = false;
                        runOnUiThread(AttendanceQrActivity.this::startCameraIfReady);
                        return;
                    }
                    runOnUiThread(() -> showFailureUi("Не удалось открыть камеру",
                            "Закрой другие приложения с камерой и попробуй снова."));
                }
            }, cameraHandler);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException failure) {
            synchronized (cameraLock) { cameraOpening = false; }
            if (mainCameraId != null && !mainCameraId.equals(selectedCameraId)) {
                Log.w("TiuAttendance", "Camera open exception, falling back to " + mainCameraId);
                selectedCameraId = mainCameraId;
                usingTeleCamera = false;
                startCameraIfReady();
                return;
            }
            showFailureUi("Ошибка камеры", "Не удалось запустить камеру устройства.");
        }
    }

    private void createCaptureSession(CameraDevice camera) {
        if (previewView == null || !previewView.isAvailable() || previewSize == null || imageReader == null) return;
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null) return;
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            Surface analysisSurface = imageReader.getSurface();

            CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            builder.addTarget(analysisSurface);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            applyZoomAndTorch(builder);
            previewRequest = builder;

            var outputs = List.of(new OutputConfiguration(previewSurface), new OutputConfiguration(analysisSurface));
            var config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs,
                    cmd -> {
                        Handler h = cameraHandler;
                        if (h != null) h.post(cmd);
                    },
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession session) {
                            synchronized (cameraLock) {
                                if (cameraDevice != camera || !resumed) {
                                    session.close();
                                    return;
                                }
                                captureSession = session;
                            }
                            try {
                                session.setRepeatingRequest(builder.build(), null, cameraHandler);
                            } catch (CameraAccessException | IllegalStateException ignored) {}
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession session) {
                            runOnUiThread(() -> showFailureUi("Ошибка превью камеры",
                                    "Не удалось настроить поток камеры."));
                        }
                    });
            camera.createCaptureSession(config);
        } catch (CameraAccessException | IllegalStateException ignored) {}
    }

    private void onFrameAvailable(ImageReader reader) {
        Image image;
        try {
            image = reader.acquireLatestImage();
        } catch (IllegalStateException closed) {
            return;
        }
        if (image == null) return;
        try {
            if (scanPaused || !resumed || !decodingBusy.compareAndSet(false, true)) return;
            try {
                String text = decoder.decode(image);
                if (text == null || text.isBlank()) return;
                URI confirmUrl = TiuAttendance.parseConfirmUrl(text);
                if (confirmUrl != null) {
                    scanPaused = true;
                    runOnUiThread(() -> {
                        if (!resumed || isFinishing() || isDestroyed()) return;
                        if (previewView != null) previewView.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                        submitQrUrl(confirmUrl);
                    });
                } else {
                    long now = SystemClock.elapsedRealtime();
                    if (!text.equals(lastHintText) || now - lastHintAt > 2_500) {
                        lastHintText = text;
                        lastHintAt = now;
                        runOnUiThread(() -> {
                            if (resultTitle != null && !scanPaused) {
                                resultTitle.setTextColor(palette.muted);
                                resultTitle.setText(getString(R.string.qr_not_tiu));
                                resultTitle.setVisibility(View.VISIBLE);
                                resultTitle.postDelayed(() -> {
                                    if (!scanPaused && lastResult == null && resultTitle != null) {
                                        resultTitle.setVisibility(View.GONE);
                                    }
                                }, 2_000);
                            }
                        });
                    }
                }
            } finally {
                decodingBusy.set(false);
            }
        } finally {
            image.close();
        }
    }

    private float effectiveMaxZoom() {
        return Math.min(maxZoom, MAX_SLIDER_ZOOM);
    }

    private float sliderProgressToZoom(int progress) {
        float maxCap = effectiveMaxZoom();
        if (maxCap <= minZoom + 0.01f) return minZoom;
        double fraction = Math.max(0, Math.min(ZOOM_SLIDER_STEPS, progress)) / (double) ZOOM_SLIDER_STEPS;
        return (float) (minZoom * Math.pow(maxCap / minZoom, fraction));
    }

    private int zoomToSliderProgress(float zoom) {
        float maxCap = effectiveMaxZoom();
        if (maxCap <= minZoom + 0.01f) return 0;
        double clamped = Math.max(minZoom, Math.min(maxCap, zoom));
        double fraction = Math.log(clamped / minZoom) / Math.log(maxCap / minZoom);
        return (int) Math.max(0, Math.min(ZOOM_SLIDER_STEPS, Math.round(fraction * ZOOM_SLIDER_STEPS)));
    }

    private void populateCameraControls() {
        if (torchButton != null) {
            torchButton.setVisibility(flashSupported ? View.VISIBLE : View.GONE);
            styleOverlayChip(torchButton, torchOn);
        }
        if (lensChip != null) {
            boolean showTeleToggle = teleCameraId != null && mainCameraId != null
                    && !teleCameraId.equals(selectedCameraId);
            lensChip.setVisibility(showTeleToggle ? View.VISIBLE : View.GONE);
            if (showTeleToggle) {
                lensChip.setText(String.format(Locale.US, "Телик %.0f×", teleOpticalFactor));
                styleOverlayChip(lensChip, usingTeleCamera);
            }
        }
        if (zoomContainer == null || zoomSlider == null || zoomValueLabel == null || zoomMaxLabel == null) return;
        float maxCap = effectiveMaxZoom();
        boolean canZoom = maxCap > minZoom + 0.05f;
        zoomContainer.setVisibility(canZoom ? View.VISIBLE : View.GONE);
        if (!canZoom) return;
        float displayMax = usingTeleCamera ? maxCap * teleOpticalFactor : maxCap;
        zoomMaxLabel.setText(String.format(Locale.US, "%.0f×", Math.min(displayMax, 20f)));
        syncZoomUi(true);
    }

    private void setZoom(float zoom, boolean syncSlider) {
        currentZoom = Math.min(Math.max(zoom, minZoom), effectiveMaxZoom());
        updateCaptureRequest();
        syncZoomUi(syncSlider);
    }

    private void syncZoomUi(boolean syncSlider) {
        if (zoomValueLabel != null) {
            float shown = usingTeleCamera ? currentZoom * teleOpticalFactor : currentZoom;
            zoomValueLabel.setText(String.format(Locale.US, "%.1f×", shown));
        }
        if (syncSlider && zoomSlider != null) {
            updatingSlider = true;
            zoomSlider.setProgress(zoomToSliderProgress(currentZoom));
            updatingSlider = false;
        }
    }

    private void toggleTeleLens() {
        if (teleCameraId == null) return;
        usingTeleCamera = !usingTeleCamera;
        currentZoom = 1f;
        stopCamera();
        startCameraIfReady();
    }

    private void toggleTorch() {
        if (!flashSupported) return;
        torchOn = !torchOn;
        updateCaptureRequest();
        populateCameraControls();
    }

    private void updateCaptureRequest() {
        synchronized (cameraLock) {
            if (captureSession == null || previewRequest == null || cameraHandler == null) return;
            applyZoomAndTorch(previewRequest);
            try {
                captureSession.setRepeatingRequest(previewRequest.build(), null, cameraHandler);
            } catch (CameraAccessException | IllegalStateException ignored) {}
        }
    }

    private void applyZoomAndTorch(CaptureRequest.Builder builder) {
        if (maxZoom > 1f) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom);
        if (flashSupported) {
            builder.set(CaptureRequest.FLASH_MODE,
                    torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        }
    }

    private void configureTransform(int viewWidth, int viewHeight) {
        if (previewView == null || previewSize == null || viewWidth <= 0 || viewHeight <= 0) return;
        int rotation = getDisplay() != null ? getDisplay().getRotation() : Surface.ROTATION_0;
        int displayDegrees = switch (rotation) {
            case Surface.ROTATION_90 -> 90;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 270;
            default -> 0;
        };
        boolean swapped = (sensorOrientation - displayDegrees + 360) % 180 != 0;
        float bufferW = swapped ? previewSize.getHeight() : previewSize.getWidth();
        float bufferH = swapped ? previewSize.getWidth() : previewSize.getHeight();
        float scaleX = bufferW / viewWidth;
        float scaleY = bufferH / viewHeight;
        float scale = Math.max(1f / scaleX, 1f / scaleY);

        Matrix matrix = new Matrix();
        float cx = viewWidth / 2f;
        float cy = viewHeight / 2f;
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
            RectF bufferRect = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float rotScale = Math.max((float) viewHeight / previewSize.getHeight(),
                    (float) viewWidth / previewSize.getWidth());
            matrix.postScale(rotScale, rotScale, cx, cy);
            matrix.postRotate(90 * (rotation - 2), cx, cy);
        } else {
            matrix.setScale(scaleX * scale, scaleY * scale, cx, cy);
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180, cx, cy);
        }
        previewView.setTransform(matrix);
    }

    private void stopCamera() {
        synchronized (cameraLock) {
            cameraOpening = false;
            torchOn = false;
            if (captureSession != null) {
                try { captureSession.close(); } catch (Exception ignored) {}
                captureSession = null;
            }
            if (cameraDevice != null) {
                try { cameraDevice.close(); } catch (Exception ignored) {}
                cameraDevice = null;
            }
            if (imageReader != null) {
                try { imageReader.close(); } catch (Exception ignored) {}
                imageReader = null;
            }
            previewRequest = null;
        }
        if (cameraThread != null) {
            cameraThread.quitSafely();
            try { cameraThread.join(400); } catch (InterruptedException ignored) {}
            cameraThread = null;
            cameraHandler = null;
        }
    }

    private void startCameraThread() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("qr-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    private void discoverCameras(CameraManager manager) throws CameraAccessException {
        if (selectedCameraId != null) return;
        String[] ids = manager.getCameraIdList();
        Log.i("TiuAttendance", "Camera IDs: " + java.util.Arrays.toString(ids));
        String bestLogical = null;
        float bestLogicalZoom = 0f;
        String firstBack = null;
        float firstBackEq = 0f;
        String bestTele = null;
        float bestTeleEq = 0f;
        String fallback = null;

        for (String id : ids) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            if (fallback == null) fallback = id;
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;

            float eqFocal = equivalentFocal(info);
            Range<Float> zRange = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            float upperZoom = zRange != null ? zRange.getUpper() : 1f;
            boolean logical = hasLogicalMultiCamera(info);

            if (firstBack == null) {
                firstBack = id;
                firstBackEq = eqFocal;
            }
            if (logical && upperZoom > bestLogicalZoom) {
                bestLogical = id;
                bestLogicalZoom = upperZoom;
            }
            if (eqFocal > bestTeleEq) {
                bestTele = id;
                bestTeleEq = eqFocal;
            }
        }
        // Check vendor-exposed logical / telephoto IDs on multi-camera Qualcomm devices if omitted from getCameraIdList.
        if (bestLogical == null) {
            for (String probe : new String[]{"4", "3", "2"}) {
                try {
                    CameraCharacteristics info = manager.getCameraCharacteristics(probe);
                    Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                    if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                    Range<Float> zRange = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                    float upperZoom = zRange != null ? zRange.getUpper() : 1f;
                    if (hasLogicalMultiCamera(info) && upperZoom > bestLogicalZoom) {
                        bestLogical = probe;
                        bestLogicalZoom = upperZoom;
                    } else {
                        float eqFocal = equivalentFocal(info);
                        if (eqFocal > bestTeleEq) {
                            bestTele = probe;
                            bestTeleEq = eqFocal;
                        }
                    }
                } catch (CameraAccessException | IllegalArgumentException | SecurityException ignored) {}
            }
        }

        mainCameraId = firstBack != null ? firstBack : fallback;
        if (bestTele != null && firstBackEq > 0f && bestTeleEq >= firstBackEq * 1.55f) {
            teleCameraId = bestTele;
            teleOpticalFactor = Math.max(1.5f, Math.min(5f, Math.round(bestTeleEq / firstBackEq * 2f) / 2f));
        }
        // Prefer logical multi-camera (seamless 1x -> 2x optical tele -> 10x), else fall back to main back camera.
        selectedCameraId = bestLogical != null ? bestLogical : mainCameraId;
    }

    private static boolean hasLogicalMultiCamera(CameraCharacteristics info) {
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return false;
        for (int cap : caps) {
            if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) return true;
        }
        return false;
    }

    private static float equivalentFocal(CameraCharacteristics info) {
        float[] focals = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focals == null || focals.length == 0 || sensor == null || sensor.getWidth() <= 0f) return 0f;
        return focals[0] * 36f / sensor.getWidth();
    }

    private static Size pickBestSize(Size[] sizes, int maxW, int maxH) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 720);
        Size best = sizes[0];
        long bestArea = 0;
        for (Size size : sizes) {
            int w = size.getWidth();
            int h = size.getHeight();
            if (w <= maxW && h <= maxH) {
                long area = (long) w * h;
                if (area > bestArea) {
                    bestArea = area;
                    best = size;
                }
            }
        }
        return best;
    }

    // ---- Navigation & UI helpers ----

    private void showOptionsMenu(View anchor) {
        var menu = new PopupMenu(this, anchor);
        if (access.enabled() && deviceSecure()) {
            menu.getMenu().add("Переподключить сессию").setOnMenuItemClickListener(item -> {
                startWarmUp(true);
                return true;
            });
        }
        menu.getMenu().add("История отметок").setOnMenuItemClickListener(item -> {
            showHistoryDialog();
            return true;
        });
        menu.getMenu().add("Добавить плитку в шторку").setOnMenuItemClickListener(item -> {
            QrTile.requestAdd(this);
            return true;
        });
        menu.getMenu().add("Открыть журнал в браузере").setOnMenuItemClickListener(item -> {
            TiuServices.openBrowser(this, TiuAttendance.HOME);
            return true;
        });
        menu.getMenu().add("Логин и пароль").setOnMenuItemClickListener(item -> {
            openVault();
            return true;
        });
        menu.show();
    }

    private void showHistoryDialog() {
        var entries = AttendanceHistory.load(this);
        if (entries.isEmpty()) {
            AppDialogs.show(new AlertDialog.Builder(this).setTitle("История отметок")
                    .setMessage("Подтверждённых отметок пока нет.")
                    .setPositiveButton("Закрыть", null), palette);
            return;
        }
        var formatter = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.forLanguageTag("ru"));
        var text = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            var e = entries.get(i);
            if (i > 0) text.append("\n\n");
            text.append(formatter.format(Instant.ofEpochMilli(e.timestamp()).atZone(Schedule.ZONE)))
                    .append(" · ").append(e.title());
            if (!e.lesson().isBlank()) text.append("\n").append(e.lesson());
            if (!e.details().isBlank()) text.append("\n").append(e.details());
        }
        AppDialogs.show(new AlertDialog.Builder(this).setTitle("История отметок")
                .setMessage(text.toString())
                .setNeutralButton("Очистить", (d, w) -> {
                    AttendanceHistory.clear(this);
                    toast("История очищена");
                })
                .setPositiveButton("Закрыть", null), palette);
    }

    private void openVault() {
        finish();
        startActivity(new Intent(this, CredentialVaultActivity.class));
    }

    private void openAppSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
    }

    private LinearLayout page() {
        var shell = new ScrollView(this);
        shell.setBackgroundColor(palette.background);
        shell.setFillViewport(true);
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            var edges = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom);
            return insets;
        });
        var content = column();
        content.setPadding(dp(20), dp(20), dp(20), dp(24));
        shell.addView(content);

        var header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        var back = action("‹", false, this::finish);
        back.setContentDescription("Назад");
        header.addView(back, new LinearLayout.LayoutParams(dp(48), -2));

        var title = text("Отметка по QR", 26, palette.text);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setAccessibilityHeading(true);
        DisplayFonts.heading(title, palette);
        var heading = new LinearLayout.LayoutParams(0, -2, 1);
        heading.setMarginStart(dp(12));
        header.addView(title, heading);

        var options = action("⋮", false, null);
        options.setTextSize(22);
        options.setContentDescription("Действия с отметкой по QR");
        options.setOnClickListener(this::showOptionsMenu);
        header.addView(options, new LinearLayout.LayoutParams(dp(48), -2));
        add(content, header, 0);

        var panel = column();
        panel.setBackground(shape(palette.card, 21));
        panel.setPadding(dp(14), dp(14), dp(14), dp(14));
        add(content, panel, 14);
        setContentView(shell);

        var bars = getWindow().getInsetsController();
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (bars != null) bars.setSystemBarsAppearance(palette.light() ? mask : 0, mask);
        return panel;
    }

    private TextView overlayChip(String label, boolean active, Runnable run) {
        var chip = text(label, 13, active ? palette.onAccent : 0xffffffff);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(dp(36));
        chip.setMinWidth(dp(44));
        chip.setPadding(dp(12), dp(6), dp(12), dp(6));
        styleOverlayChip(chip, active);
        chip.setOnClickListener(v -> run.run());
        return chip;
    }

    private void styleOverlayChip(TextView chip, boolean active) {
        chip.setTextColor(active ? palette.onAccent : 0xffffffff);
        chip.setBackground(shape(active ? palette.accent : 0x99000000, 12));
    }

    private Button action(String label, boolean primary, Runnable run) {
        var item = new Button(this);
        item.setText(label);
        item.setAllCaps(false);
        item.setTextColor(primary ? palette.onAccent : palette.text);
        item.setMinHeight(dp(48));
        item.setBackground(new RippleDrawable(ColorStateList.valueOf(0x307f7f7f),
                shape(primary ? palette.accent : palette.control, 14), null));
        if (run != null) item.setOnClickListener(view -> run.run());
        return item;
    }

    private TextView text(String value, int size, int color) {
        var item = new TextView(this);
        item.setText(value);
        item.setTextSize(size);
        item.setTextColor(color);
        return item;
    }

    private LinearLayout column() {
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int gap) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(gap);
        parent.addView(child, params);
    }

    private GradientDrawable shape(int color, int radius) {
        var drawable = new GradientDrawable();
        drawable.setCornerRadius(dp(radius));
        drawable.setColor(color);
        return drawable;
    }

    private int dp(int count) { return Math.round(count * getResources().getDisplayMetrics().density); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }

    private static final class ViewfinderOverlay extends View {
        private final Paint scrim = new Paint();
        private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float arm;

        ViewfinderOverlay(Context context, int accent) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            scrim.setColor(0x55000000);
            corner.setColor(accent);
            corner.setStyle(Paint.Style.STROKE);
            corner.setStrokeWidth(3f * density);
            corner.setStrokeCap(Paint.Cap.ROUND);
            arm = 24f * density;
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float side = Math.min(w, h) * 0.64f;
            float left = (w - side) / 2f;
            float top = (h - side) / 2f;
            float right = left + side;
            float bottom = top + side;

            canvas.drawRect(0, 0, w, top, scrim);
            canvas.drawRect(0, bottom, w, h, scrim);
            canvas.drawRect(0, top, left, bottom, scrim);
            canvas.drawRect(right, top, w, bottom, scrim);

            canvas.drawLine(left, top, left + arm, top, corner);
            canvas.drawLine(left, top, left, top + arm, corner);
            canvas.drawLine(right, top, right - arm, top, corner);
            canvas.drawLine(right, top, right, top + arm, corner);
            canvas.drawLine(left, bottom, left + arm, bottom, corner);
            canvas.drawLine(left, bottom, left, bottom - arm, corner);
            canvas.drawLine(right, bottom, right - arm, bottom, corner);
            canvas.drawLine(right, bottom, right, bottom - arm, corner);
        }
    }
}
