package tw.gc313.monitor;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.herohan.uvcapp.CameraException;
import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.UVCCamera;
import com.serenegiant.utils.UVCUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public final class MonitorActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int CAMERA_PERMISSION = 1;
    private static final int AUDIO_PERMISSION = 2;
    private static final int BACKGROUND = 0xff0b0e12;
    private static final int PANEL = 0xff13191f;
    private static final int BORDER = 0xff2a343e;
    private static final int WHITE = 0xfff1f5f7;
    private static final int MUTED = 0xffa7b5bf;
    private static final int MINT = 0xff76e3c2;
    private static final int AMBER = 0xffffcc87;
    private static final long FRAME_TIMEOUT_MS = 3_500;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable frameTimeout = this::checkFrames;
    private final OnBackInvokedCallback exitFullscreen = () -> setFullscreen(false);
    private final AudioDeviceCallback audioDevicesChanged = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] devices) {
            refreshAudio();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) {
            refreshAudio();
        }
    };

    private final SmoothPreview.Listener smoothFrames = new SmoothPreview.Listener() {
        @Override
        public void inputReady(SmoothPreview view, SurfaceTexture input) {
            if (smoothPreview == view) setTarget(input);
        }

        @Override
        public void inputDestroyed(SmoothPreview view) {
            if (smoothPreview == view) setTarget(null);
        }

        @Override
        public void frameDrawn(SmoothPreview view) {
            if (smoothPreview == view && target != null) onPreviewFrame();
        }

        @Override
        public void failed(SmoothPreview view) {
            if (smoothPreview != view) return;
            applyPresentation(PreviewPresentation.FIT);
            Toast.makeText(MonitorActivity.this, "無法啟用平滑放大，已切回一般顯示。",
                Toast.LENGTH_SHORT).show();
        }
    };

    private FrameLayout root;
    private FrameLayout stage;
    private FrameLayout previewLayer;
    private FrameLayout placeholder;
    private TextureView preview;
    private SmoothPreview smoothPreview;
    private TextView hint;
    private TextView status;
    private TextView deviceLabel;
    private TextView modeButton;
    private TextView fullscreenButton;
    private TextView audioButton;
    private LinearLayout toolbar;
    private LinearLayout footer;

    private CameraHelper helper;
    private UsbAudioMonitor audioMonitor;
    private AudioManager audioManager;
    private UsbManager usbManager;
    private UsbDevice selected;
    private SurfaceTexture directSurface;
    private SurfaceTexture target;
    private Size currentMode;
    private Size preferredMode;
    private PreviewPresentation presentation = PreviewPresentation.FIT;
    private List<Size> modes = List.of();
    private boolean cameraOpen;
    private boolean cameraPermissionPending;
    private boolean audioPermissionPending;
    private boolean audioRequested;
    private boolean visible;
    private boolean fullscreen;
    private boolean receivingFrames;
    private long lastFrame;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        UVCUtils.init(getApplication());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        audioManager = getSystemService(AudioManager.class);
        usbManager = getSystemService(UsbManager.class);
        audioMonitor = new UsbAudioMonitor(main, this::audioStateChanged);
        buildLayout();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        audioManager.registerAudioDeviceCallback(audioDevicesChanged, main);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            connect();
        } else {
            showCameraPermissionHint();
        }
    }

    @Override
    protected void onStop() {
        visible = false;
        audioManager.unregisterAudioDeviceCallback(audioDevicesChanged);
        releaseCamera();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        audioMonitor.close();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == AUDIO_PERMISSION) {
            audioPermissionPending = false;
            if (!hasAudioPermission()) {
                audioRequested = false;
                audioMessage("請在 App 權限中允許麥克風，才能接收 USB 擷取卡的聲音。");
            }
            refreshAudio();
            return;
        }
        if (code != CAMERA_PERMISSION) return;
        cameraPermissionPending = false;
        if (!visible) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            connect();
        } else {
            showCameraPermissionHint();
        }
    }

    private void reconnect() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (cameraPermissionPending) return;
            cameraPermissionPending = true;
            requestPermissions(new String[] { Manifest.permission.CAMERA }, CAMERA_PERMISSION);
            return;
        }
        releaseCamera();
        connect();
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void toggleAudio() {
        if (audioPermissionPending) return;
        if (audioRequested) {
            audioRequested = false;
            refreshAudio();
            return;
        }
        if (!cameraOpen || selected == null) {
            audioMessage("請先連接 USB 擷取裝置。");
            return;
        }
        audioRequested = true;
        if (!hasAudioPermission()) {
            audioPermissionPending = true;
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, AUDIO_PERMISSION);
        }
        refreshAudio();
    }

    private void refreshAudio() {
        if (!visible || !cameraOpen || selected == null || !audioRequested || !hasAudioPermission()) {
            audioMonitor.stop();
            audioButton.setText(audioRequested && visible ? "等待音訊" : "開啟聲音");
            return;
        }
        AudioDeviceInfo input = UsbAudioMonitor.findInput(audioManager, usbManager, selected);
        if (input == null) {
            audioMonitor.stop();
            audioButton.setText("等待音訊");
            return;
        }
        audioMonitor.start(input);
    }

    private void audioStateChanged(UsbAudioMonitor.State state) {
        switch (state) {
            case STARTING -> audioButton.setText("啟動音訊");
            case PLAYING -> audioButton.setText("靜音");
            case FAILED -> {
                audioRequested = false;
                refreshAudio();
                audioMessage("USB 音訊中斷或無法啟動。請確認擷取卡連線，再試一次。");
            }
        }
    }

    private void audioMessage(String message) {
        if (visible) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void showCameraPermissionHint() {
        showStatus("需要相機權限", AMBER,
            "Android 使用相機權限管理 USB 影像擷取。點選「重新連線」授權。"
            + "\n若未出現授權提示，請到系統的 App 權限設定開啟相機。");
    }

    private void connect() {
        if (!visible || helper != null) return;
        CameraHelper connection = new CameraHelper();
        connection.setVideoCaptureConfig(connection.getVideoCaptureConfig().setAudioCaptureEnable(false));
        helper = connection;
        connection.setStateCallback(new CaptureCallbacks(connection));
        showWaitingForDevice();
        selectDevice(null);
    }

    private void selectDevice(UsbDevice attached) {
        if (selected != null || helper == null) return;
        List<UsbDevice> devices = helper.getDeviceList();
        UsbDevice device = devices == null ? attached : devices.stream()
            .filter(MonitorActivity::isVideoDevice)
            .sorted(Comparator.comparing((UsbDevice item) -> !isGc313(item))
                .thenComparing(UsbDevice::getDeviceName))
            .findFirst().orElse(attached);
        if (device == null || !isVideoDevice(device)) return;

        selected = device;
        deviceLabel.setText(deviceName(device));
        showStatus("正在連線", MUTED, "如有 USB 存取提示，請允許 GC313 Monitor 使用擷取裝置。");
        helper.selectDevice(device);
    }

    private static boolean isVideoDevice(UsbDevice device) {
        if (device.getDeviceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        for (int index = 0; index < device.getInterfaceCount(); index++) {
            if (device.getInterface(index).getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        }
        return false;
    }

    private static boolean isGc313(UsbDevice device) {
        String name = deviceName(device).toLowerCase(Locale.ROOT);
        return name.contains("gc313") || name.contains("elite go");
    }

    private static String deviceName(UsbDevice device) {
        String name = device.getProductName();
        return name == null || name.trim().isEmpty() ? "USB 擷取裝置" : name;
    }

    private void releaseCamera() {
        CameraHelper closing = helper;
        helper = null;
        selected = null;
        resetPreview();
        if (closing != null) closing.release();
    }

    private void resetPreview() {
        stopFrameCheck();
        cameraOpen = false;
        refreshAudio();
        currentMode = null;
        modes = List.of();
        modeButton.setText("擷取模式");
        modeButton.setEnabled(false);
        modeButton.setAlpha(0.55f);
        fitPreview();
    }

    private void showWaitingForDevice() {
        deviceLabel.setText("GC313 Pro · USB-C");
        showStatus("等待擷取裝置", MUTED,
            "將訊號源接到 GC313 Pro 的 C1，將平板接到 C2。");
    }

    private final class CaptureCallbacks implements ICameraHelper.StateCallback {
        private final CameraHelper connection;

        CaptureCallbacks(CameraHelper connection) {
            this.connection = connection;
        }

        private boolean active(UsbDevice device) {
            return helper == connection && device.equals(selected);
        }

        @Override
        public void onAttach(UsbDevice device) {
            if (helper == connection && isVideoDevice(device)) selectDevice(device);
        }

        @Override
        public void onDeviceOpen(UsbDevice device, boolean firstOpen) {
            if (!active(device)) return;
            showStatus("正在開啟擷取裝置", MUTED, "正在讀取 USB 影像格式。");
            Size initialMode = preferredMode != null ? preferredMode
                : new Size(UVCCamera.UVC_VS_FRAME_MJPEG, 1920, 1080, 60, List.of(60));
            connection.openCamera(initialMode);
        }

        @Override
        public void onCameraOpen(UsbDevice device) {
            if (!active(device)) return;
            currentMode = connection.getPreviewSize();
            modes = listModes(connection.getSupportedSizeList());
            modeButton.setText(currentMode == null ? "擷取模式" : modeName(currentMode));
            modeButton.setEnabled(!modes.isEmpty());
            modeButton.setAlpha(modes.isEmpty() ? 0.55f : 1f);
            fitPreview();
            cameraOpen = true;
            connection.startPreview();
            if (target != null) {
                connection.addSurface(target, false);
                startFrameCheck();
            } else {
                showStatus("正在準備預覽", MUTED, "已開啟 USB 擷取，正在準備顯示。");
            }
            refreshAudio();
        }

        @Override
        public void onCameraClose(UsbDevice device) {
            if (active(device)) {
                cameraOpen = false;
                stopFrameCheck();
                refreshAudio();
            }
        }

        @Override
        public void onDeviceClose(UsbDevice device) {
            disconnected(device);
        }

        @Override
        public void onDetach(UsbDevice device) {
            disconnected(device);
        }

        private void disconnected(UsbDevice device) {
            if (!active(device)) return;
            selected = null;
            resetPreview();
            showWaitingForDevice();
        }

        @Override
        public void onCancel(UsbDevice device) {
            if (!active(device)) return;
            showStatus("需要 USB 存取權", AMBER,
                "點選「重新連線」，再允許使用 USB 擷取裝置。");
        }

        @Override
        public void onError(UsbDevice device, CameraException error) {
            if (!active(device)) return;
            resetPreview();
            String details = error.getCode() == CameraException.CAMERA_OPEN_ERROR_BUSY
                ? "請關閉正在使用擷取裝置的 App，再點選「重新連線」。"
                : "請確認 GC313 Pro 有供電，並重新插拔接在 C2 的資料線。";
            showStatus("無法開啟擷取裝置", AMBER, details);
        }
    }

    private static List<Size> listModes(List<Size> advertised) {
        List<Size> result = new ArrayList<>();
        if (advertised == null) return result;

        for (Size size : advertised) {
            List<Integer> rates = size.fpsList == null || size.fpsList.isEmpty()
                ? List.of(size.fps) : size.fpsList;
            for (int fps : rates) {
                if (fps <= 0 || size.width <= 0 || size.height <= 0) continue;
                Size mode = new Size(size.type, size.width, size.height, fps, List.of(fps));
                if (result.stream().noneMatch(existing -> sameMode(existing, mode))) {
                    result.add(mode);
                }
            }
        }

        result.sort(Comparator.comparingInt((Size size) -> size.width * size.height)
            .thenComparingInt(size -> size.fps).reversed().thenComparingInt(size -> size.type));
        return result;
    }

    private static boolean sameMode(Size first, Size second) {
        return first != null && second != null && first.type == second.type
            && first.width == second.width && first.height == second.height && first.fps == second.fps;
    }

    private static String modeName(Size size) {
        String format = size.type == UVCCamera.UVC_VS_FRAME_MJPEG ? "MJPEG" : "YUY2";
        return size.width + "×" + size.height + " · " + size.fps + " fps · " + format;
    }

    private void chooseMode() {
        if (!cameraOpen || modes.isEmpty()) return;
        List<Size> options = modes;
        String[] labels = new String[options.size()];
        int checked = -1;
        for (int index = 0; index < options.size(); index++) {
            Size size = options.get(index);
            labels[index] = modeName(size);
            if (sameMode(size, currentMode)) checked = index;
        }

        new AlertDialog.Builder(this)
            .setTitle("擷取模式")
            .setSingleChoiceItems(labels, checked, (dialog, index) -> {
                dialog.dismiss();
                applyMode(options.get(index));
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void applyMode(Size mode) {
        if (!cameraOpen || helper == null || sameMode(currentMode, mode)) return;
        preferredMode = mode;
        CameraHelper connection = helper;
        if (target != null) connection.removeSurface(target);
        resetPreview();
        showStatus("切換擷取模式", MUTED, modeName(mode));
        connection.closeCamera();
        connection.openCamera(mode);
    }

    private void startFrameCheck() {
        stopFrameCheck();
        showStatus("等待影像", MUTED, "已開啟 USB 擷取，正在等待畫面。");
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS);
    }

    private void stopFrameCheck() {
        main.removeCallbacks(frameTimeout);
        receivingFrames = false;
        lastFrame = 0;
    }

    private void checkFrames() {
        if (!cameraOpen || target == null) return;
        long elapsed = SystemClock.uptimeMillis() - lastFrame;
        if (lastFrame == 0 || elapsed >= FRAME_TIMEOUT_MS) {
            receivingFrames = false;
            showStatus("未收到影像", AMBER,
                "確認訊號源已開啟、GC313 Pro 已供電，或切換較低的擷取模式。");
            return;
        }
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS - elapsed);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        directSurface = surface;
        if (smoothPreview == null) setTarget(surface);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        if (directSurface == surface) directSurface = null;
        if (target == surface) setTarget(null);
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        if (target == surface) onPreviewFrame();
    }

    private void setTarget(SurfaceTexture next) {
        if (target == next) return;
        SurfaceTexture previous = target;
        target = next;
        if (helper == null || !cameraOpen) return;
        if (previous != null) helper.removeSurface(previous);
        if (next == null) {
            stopFrameCheck();
            showStatus("正在準備預覽", MUTED, "已開啟 USB 擷取，正在準備顯示。");
        } else {
            helper.addSurface(next, false);
            startFrameCheck();
        }
    }

    private void onPreviewFrame() {
        if (!cameraOpen) return;
        lastFrame = SystemClock.uptimeMillis();
        if (!receivingFrames) {
            receivingFrames = true;
            showStatus("收到影像", MINT, null);
            main.removeCallbacks(frameTimeout);
            main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS);
        }
    }

    private void showStatus(String text, int color, String message) {
        status.setText(text);
        status.setTextColor(color);
        hint.setText(message);
        placeholder.setVisibility(message == null ? View.GONE : View.VISIBLE);
    }

    private void buildLayout() {
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int types = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            var bars = insets.getInsets(types);
            var cutout = insets.getInsets(WindowInsets.Type.displayCutout());
            if (fullscreen) {
                column.setPadding(cutout.left, cutout.top, cutout.right, cutout.bottom);
            } else {
                column.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return WindowInsets.CONSUMED;
        });

        toolbar = row();
        toolbar.setPadding(dp(24), dp(8), dp(24), dp(8));
        column.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        TextView title = text("GC313 Monitor", 23, WHITE, true);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        audioButton = control("開啟聲音", this::toggleAudio);
        LinearLayout.LayoutParams audioParams = new LinearLayout.LayoutParams(-2, -2);
        audioParams.setMarginEnd(dp(8));
        toolbar.addView(audioButton, audioParams);
        TextView previewButton = control("顯示模式", this::choosePresentation);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(-2, -2);
        previewParams.setMarginEnd(dp(8));
        toolbar.addView(previewButton, previewParams);
        fullscreenButton = control("全螢幕", () -> setFullscreen(true));
        toolbar.addView(fullscreenButton);

        stage = new FrameLayout(this);
        stage.setBackgroundColor(Color.BLACK);
        stage.setOnClickListener(view -> setFullscreen(!fullscreen));
        stage.setContentDescription("預覽畫面，點一下切換全螢幕");
        column.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        previewLayer = new FrameLayout(this);
        previewLayer.setBackgroundColor(Color.BLACK);
        previewLayer.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(previewLayer, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        stage.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> fitPreview());

        placeholder = new FrameLayout(this);
        placeholder.setBackgroundColor(0xf5000000);
        stage.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));
        hint = text("", 16, MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(18), dp(10), dp(18), dp(10));
        hint.setMaxWidth(dp(500));
        FrameLayout.LayoutParams hintParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        hintParams.setMargins(dp(16), dp(16), dp(16), dp(16));
        placeholder.addView(hint, hintParams);

        footer = row();
        footer.setPadding(dp(24), dp(8), dp(24), dp(8));
        column.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout connectionInfo = new LinearLayout(this);
        connectionInfo.setOrientation(LinearLayout.VERTICAL);
        footer.addView(connectionInfo, new LinearLayout.LayoutParams(0, -2, 1));
        status = text("等待擷取裝置", 15, MINT, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        deviceLabel = text("GC313 Pro · USB-C", 12, MUTED, false);
        deviceLabel.setSingleLine();
        connectionInfo.addView(status);
        connectionInfo.addView(deviceLabel);

        modeButton = control("擷取模式", this::chooseMode);
        modeButton.setEnabled(false);
        modeButton.setAlpha(0.55f);
        TextView retry = control("重新連線", this::reconnect);
        footer.addView(modeButton);
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(-2, -2);
        retryParams.setMarginStart(dp(8));
        footer.addView(retry, retryParams);
        setContentView(root);
    }

    private void choosePresentation() {
        PreviewPresentation[] options = PreviewPresentation.values();
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = options[i].label;
        new AlertDialog.Builder(this)
            .setTitle("顯示模式")
            .setSingleChoiceItems(labels, presentation.ordinal(), (dialog, index) -> {
                dialog.dismiss();
                applyPresentation(options[index]);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void applyPresentation(PreviewPresentation requested) {
        presentation = requested;
        fitPreview();
    }

    private void fitPreview() {
        if (stage == null || previewLayer == null || stage.getWidth() == 0 || stage.getHeight() == 0) return;
        int frameWidth = currentMode == null ? 16 : currentMode.width;
        int frameHeight = currentMode == null ? 9 : currentMode.height;
        PreviewPresentation.Dimensions output = presentation.fit(
            stage.getWidth(), stage.getHeight(), frameWidth, frameHeight, currentMode != null);
        resizePreviewView(previewLayer, output.width(), output.height());

        boolean smooth = presentation == PreviewPresentation.SMOOTH && currentMode != null;
        if (smoothPreview != null && (!smooth || !smoothPreview.matchesSource(frameWidth, frameHeight))) {
            SmoothPreview previous = smoothPreview;
            smoothPreview = null;
            setTarget(null);
            previewLayer.removeView(previous);
        }
        if (smooth) {
            if (smoothPreview == null) {
                setTarget(null);
                preview.setVisibility(View.INVISIBLE);
                smoothPreview = new SmoothPreview(this, frameWidth, frameHeight, smoothFrames);
                previewLayer.addView(smoothPreview, new FrameLayout.LayoutParams(-1, -1));
            }
        } else {
            preview.setVisibility(View.VISIBLE);
            setTarget(directSurface);
        }
    }

    private void resizePreviewView(View view, int width, int height) {
        var params = view.getLayoutParams();
        if (params.width != width || params.height != height) {
            params.width = width;
            params.height = height;
            view.setLayoutParams(params);
        }
    }

    private void setFullscreen(boolean enabled) {
        if (fullscreen == enabled) return;
        fullscreen = enabled;
        int visibility = enabled ? View.GONE : View.VISIBLE;
        toolbar.setVisibility(visibility);
        footer.setVisibility(visibility);
        WindowInsetsController controller = getWindow().getInsetsController();
        if (enabled) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsets.Type.systemBars());
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, exitFullscreen);
        } else {
            controller.show(WindowInsets.Type.systemBars());
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(exitFullscreen);
            fullscreenButton.requestFocus();
        }
        root.requestApplyInsets();
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return text;
    }

    private TextView control(String label, Runnable action) {
        TextView control = text(label, 14, WHITE, true);
        control.setGravity(Gravity.CENTER);
        control.setMinHeight(dp(48));
        control.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(PANEL);
        shape.setCornerRadius(dp(9));
        shape.setStroke(dp(1), BORDER);
        control.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3376e3c2), shape, null));
        control.setFocusable(true);
        control.setOnClickListener(view -> action.run());
        control.setAccessibilityDelegate(new android.view.View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(android.view.View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return control;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
