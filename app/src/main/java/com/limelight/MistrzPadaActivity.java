package com.limelight;

import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.limelight.binding.input.BluetoothHidRumble;
import com.limelight.binding.input.driver.MenuUsbGamepads;
import com.limelight.nvstream.input.ControllerPacket;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Offline fullscreen WebView host for "Mistrz Pada" educational gamepad minigames.
 *
 * Bridges both USB gamepads held by Moonlight's user-space driver (MenuUsbGamepads.RawListener)
 * and Android/Bluetooth gamepads directly into JS via window.NativePad, with dual-rumble haptics
 * routed through MenuUsbGamepads.rumble() or BluetoothHidRumble (avoiding Android 14 InputReader
 * crash on TCL firmware). Gamepad B never exits this activity; exit with TV remote Back or hold
 * Start + Select for 1 second.
 */
public class MistrzPadaActivity extends Activity implements MenuUsbGamepads.RawListener {

    private static final long EXIT_HOLD_MS = 1000;
    private static final int EXIT_COMBO = ControllerPacket.PLAY_FLAG | ControllerPacket.BACK_FLAG;
    private static final int DPAD_MASK = ControllerPacket.UP_FLAG | ControllerPacket.DOWN_FLAG
            | ControllerPacket.LEFT_FLAG | ControllerPacket.RIGHT_FLAG;

    private WebView webView;
    private BluetoothHidRumble btHidRumble;
    private final Set<String> preludesRun = new HashSet<>();
    private final Map<String, BluetoothHidRumble.ReportFormat> formatCache = new HashMap<>();
    private final ExecutorService rumbleExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mistrz-pada-rumble");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong rumbleSeq = new AtomicLong(0);

    // Synchronized pad snapshot shared with WebView JS bridge thread
    private final Object padLock = new Object();
    private boolean connected;
    private boolean activeIsUsb;
    private int activeUsbId = -1;
    private InputDevice activeBtDevice;
    private int activeBtVendorId;
    private int activeBtProductId;
    private String activePadName = "";
    private float lx, ly, rx, ry, lt, rt;
    private int buttons;
    private int btButtons;
    private float btLt, btRt;
    private long exitComboDownAtMs;
    private String cachedPollSnapshot = "0|0.000,0.000,0.000,0.000,0.000,0.000|0|";
    private boolean snapshotDirty = false;

    private final Map<Integer, String> usbPadNames = new HashMap<>();
    private final Runnable usbPadsChanged = this::refreshUsbPads;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setBackgroundColor(Color.parseColor("#080B22"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#080B22"));
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new NativePadBridge(), "NativePad");
        setContentView(webView);

        hideSystemBars();
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int targetScalePct = Math.max(50, Math.round((dm.widthPixels / 1440f) * 100f));
        webView.setInitialScale(targetScalePct);
        webView.requestFocus();
        webView.loadUrl("file:///android_asset/mistrz_pada.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        if (BluetoothHidRumble.hasPermission(this) && btHidRumble == null) {
            btHidRumble = BluetoothHidRumble.openIfAvailable(this);
        }
        MenuUsbGamepads.setRawListener(this);
        MenuUsbGamepads.addObserver(usbPadsChanged);
        refreshUsbPads();
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
            webView.requestFocus();
        }
    }

    @Override
    protected void onPause() {
        stopRumbleNow();
        MenuUsbGamepads.setRawListener(null);
        MenuUsbGamepads.removeObserver(usbPadsChanged);
        if (webView != null) {
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopRumbleNow();
        if (btHidRumble != null) {
            btHidRumble.close();
            btHidRumble = null;
        }
        rumbleExecutor.shutdownNow();
        if (webView != null) {
            webView.removeJavascriptInterface("NativePad");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
        }
    }

    private void hideSystemBars() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    private void refreshUsbPads() {
        List<MenuUsbGamepads.Pad> list = MenuUsbGamepads.getPads();
        synchronized (padLock) {
            usbPadNames.clear();
            for (MenuUsbGamepads.Pad p : list) {
                usbPadNames.put(p.controllerId, p.name != null ? p.name : "USB Gamepad");
            }
            if (activeIsUsb && !usbPadNames.containsKey(activeUsbId)) {
                activeIsUsb = false;
                activeUsbId = -1;
                if (activeBtDevice == null) {
                    connected = false;
                    activePadName = "";
                    lx = ly = rx = ry = lt = rt = 0f;
                    buttons = 0;
                    snapshotDirty = true;
                }
            }
        }
    }

    private static String sanitizePadName(String name) {
        if (name == null) {
            return "";
        }
        return name.replace('|', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private static boolean isNintendoPadName(String name) {
        if (name == null) {
            return false;
        }
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("nintendo") || n.contains("switch")
                || n.contains("joy-con") || n.contains("joycon")
                || n.contains("pro controller");
    }

    private static boolean isNintendoGamepad(InputDevice dev) {
        return dev != null && (dev.getVendorId() == 0x057e || isNintendoPadName(dev.getName()));
    }

    private static boolean isGamepad(InputDevice dev) {
        if (dev == null) {
            return false;
        }
        int sources = dev.getSources();
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private static int flagForKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: return ControllerPacket.A_FLAG;
            case KeyEvent.KEYCODE_BUTTON_B: return ControllerPacket.B_FLAG;
            case KeyEvent.KEYCODE_BUTTON_X: return ControllerPacket.X_FLAG;
            case KeyEvent.KEYCODE_BUTTON_Y: return ControllerPacket.Y_FLAG;
            case KeyEvent.KEYCODE_BUTTON_L1: return ControllerPacket.LB_FLAG;
            case KeyEvent.KEYCODE_BUTTON_R1: return ControllerPacket.RB_FLAG;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return ControllerPacket.LS_CLK_FLAG;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return ControllerPacket.RS_CLK_FLAG;
            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_MENU: return ControllerPacket.PLAY_FLAG;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
            case KeyEvent.KEYCODE_BACK: return ControllerPacket.BACK_FLAG;
            case KeyEvent.KEYCODE_BUTTON_MODE: return ControllerPacket.SPECIAL_BUTTON_FLAG;
            case KeyEvent.KEYCODE_MEDIA_RECORD: return ControllerPacket.MISC_FLAG;
            case KeyEvent.KEYCODE_DPAD_UP: return ControllerPacket.UP_FLAG;
            case KeyEvent.KEYCODE_DPAD_DOWN: return ControllerPacket.DOWN_FLAG;
            case KeyEvent.KEYCODE_DPAD_LEFT: return ControllerPacket.LEFT_FLAG;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return ControllerPacket.RIGHT_FLAG;
            default: return 0;
        }
    }

    private void updateExitComboLocked(int currentButtons) {
        if ((currentButtons & EXIT_COMBO) == EXIT_COMBO) {
            long now = SystemClock.uptimeMillis();
            if (exitComboDownAtMs == 0) {
                exitComboDownAtMs = now;
            } else if (now - exitComboDownAtMs >= EXIT_HOLD_MS) {
                exitComboDownAtMs = 0;
                runOnUiThread(this::finish);
            }
        } else {
            exitComboDownAtMs = 0;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        InputDevice dev = event.getDevice();
        if (!isGamepad(dev)) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                    finish();
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }

        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        int flag = flagForKey(event.getKeyCode());
        if (isNintendoGamepad(dev) && (flag & DPAD_MASK) != 0) {
            flag = 0;
        }
        synchronized (padLock) {
            connected = true;
            activeIsUsb = false;
            activeUsbId = -1;
            activeBtDevice = dev;
            activeBtVendorId = dev.getVendorId();
            activeBtProductId = dev.getProductId();
            activePadName = sanitizePadName(dev.getName() != null ? dev.getName() : "Gamepad");

            if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_L2) {
                btLt = down ? Math.max(btLt, 1f) : 0f;
            } else if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_R2) {
                btRt = down ? Math.max(btRt, 1f) : 0f;
            }
            if (flag != 0) {
                btButtons = down ? (btButtons | flag) : (btButtons & ~flag);
            }
            lt = btLt;
            rt = btRt;
            buttons = btButtons;
            snapshotDirty = true;
            updateExitComboLocked(buttons);
        }
        // Always consume gamepad keys so B / Circle never exits the activity
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        InputDevice dev = event.getDevice();
        if (!isGamepad(dev) || (event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return super.dispatchGenericMotionEvent(event);
        }

        float nLx = event.getAxisValue(MotionEvent.AXIS_X);
        float nLy = event.getAxisValue(MotionEvent.AXIS_Y);
        boolean zStick = dev.getMotionRange(MotionEvent.AXIS_Z) != null;
        float nRx = event.getAxisValue(zStick ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RX);
        float nRy = event.getAxisValue(zStick ? MotionEvent.AXIS_RZ : MotionEvent.AXIS_RY);
        float nLt = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE));
        float nRt = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS));
        float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);

        synchronized (padLock) {
            connected = true;
            activeIsUsb = false;
            activeUsbId = -1;
            activeBtDevice = dev;
            activeBtVendorId = dev.getVendorId();
            activeBtProductId = dev.getProductId();
            activePadName = sanitizePadName(dev.getName() != null ? dev.getName() : "Gamepad");

            lx = nLx;
            ly = nLy;
            rx = nRx;
            ry = nRy;
            btLt = nLt;
            btRt = nRt;
            lt = nLt;
            rt = nRt;

            int nextBtns = btButtons & ~DPAD_MASK;
            if (!isNintendoGamepad(dev)) {
                if (hatX < -0.5f) nextBtns |= ControllerPacket.LEFT_FLAG;
                if (hatX > 0.5f) nextBtns |= ControllerPacket.RIGHT_FLAG;
                if (hatY < -0.5f) nextBtns |= ControllerPacket.UP_FLAG;
                if (hatY > 0.5f) nextBtns |= ControllerPacket.DOWN_FLAG;
            }
            btButtons = nextBtns;
            buttons = nextBtns;
            snapshotDirty = true;
            updateExitComboLocked(buttons);
        }
        return true;
    }

    @Override
    public void onUsbPadState(int controllerId, int buttonFlags, float leftStickX, float leftStickY,
                              float rightStickX, float rightStickY, float leftTrigger, float rightTrigger) {
        synchronized (padLock) {
            String name = usbPadNames.get(controllerId);
            if (name == null) {
                refreshUsbPads();
                name = usbPadNames.get(controllerId);
            }
            connected = true;
            activeIsUsb = true;
            activeUsbId = controllerId;
            activePadName = sanitizePadName(name != null ? name : "USB Gamepad");
            if (isNintendoPadName(activePadName)) {
                buttonFlags &= ~DPAD_MASK;
            }
            lx = leftStickX;
            ly = leftStickY;
            rx = rightStickX;
            ry = rightStickY;
            lt = leftTrigger;
            rt = rightTrigger;
            buttons = buttonFlags;
            snapshotDirty = true;
            updateExitComboLocked(buttons);
        }
    }

    @Override
    public void onUsbPadMotion(int controllerId, byte motionType, float x, float y, float z) {
        // Unused by Mistrz Pada
    }

    private void stopRumbleNow() {
        rumbleSeq.incrementAndGet();
        final boolean isUsb;
        final int usbId;
        final InputDevice btDev;
        final int vid;
        final int pid;
        synchronized (padLock) {
            isUsb = activeIsUsb;
            usbId = activeUsbId;
            btDev = activeBtDevice;
            vid = activeBtVendorId;
            pid = activeBtProductId;
        }
        if (isUsb && usbId >= 0) {
            try {
                MenuUsbGamepads.rumble(usbId, (short) 0, (short) 0, (short) 0, (short) 0);
            } catch (Throwable ignored) {}
        } else if (btHidRumble != null && btDev != null && btHidRumble.isReady()) {
            try {
                BluetoothDevice dev = btHidRumble.resolve(btDev);
                if (dev != null) {
                    BluetoothHidRumble.ReportFormat fmt = getFormatFor(dev.getAddress(), vid, pid);
                    if (fmt != null) {
                        btHidRumble.send(dev, fmt.build((short) 0, (short) 0, (short) 0, (short) 0));
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private BluetoothHidRumble.ReportFormat getFormatFor(String mac, int vid, int pid) {
        if (mac == null) {
            return null;
        }
        synchronized (formatCache) {
            if (!formatCache.containsKey(mac)) {
                formatCache.put(mac, BluetoothHidRumble.reportFormatFor(vid, pid));
            }
            return formatCache.get(mac);
        }
    }

    private static short magToShort(float mag) {
        float clamped = Math.max(0f, Math.min(1f, mag));
        return (short) Math.round(clamped * 65535f);
    }

    private final class NativePadBridge {

        @JavascriptInterface
        public String poll() {
            synchronized (padLock) {
                if ((buttons & EXIT_COMBO) == EXIT_COMBO) {
                    updateExitComboLocked(buttons);
                }
                if (snapshotDirty) {
                    cachedPollSnapshot = String.format(Locale.ROOT, "%d|%.3f,%.3f,%.3f,%.3f,%.3f,%.3f|%d|%s",
                            connected ? 1 : 0, lx, ly, rx, ry, lt, rt, buttons, activePadName);
                    snapshotDirty = false;
                }
                return cachedPollSnapshot;
            }
        }

        @JavascriptInterface
        public void rumble(int durationMs, float weak, float strong) {
            final int dur = Math.max(20, Math.min(450, durationMs));
            final short low = magToShort(strong);
            final short high = magToShort(weak);
            final long seq = rumbleSeq.incrementAndGet();

            final boolean isUsb;
            final int usbId;
            final InputDevice btDev;
            final int vid;
            final int pid;
            synchronized (padLock) {
                isUsb = activeIsUsb;
                usbId = activeUsbId;
                btDev = activeBtDevice;
                vid = activeBtVendorId;
                pid = activeBtProductId;
            }

            if (rumbleExecutor.isShutdown()) {
                return;
            }
            rumbleExecutor.execute(() -> {
                if (rumbleSeq.get() != seq) {
                    return;
                }
                if (isUsb && usbId >= 0) {
                    MenuUsbGamepads.rumble(usbId, low, high, (short) 0, (short) 0);
                    SystemClock.sleep(dur);
                    if (rumbleSeq.get() == seq) {
                        MenuUsbGamepads.rumble(usbId, (short) 0, (short) 0, (short) 0, (short) 0);
                    }
                    return;
                }
                BluetoothHidRumble hid = btHidRumble;
                if (hid == null || btDev == null || !hid.isReady()) {
                    return;
                }
                BluetoothDevice dev = hid.resolve(btDev);
                if (dev == null) {
                    return;
                }
                String mac = dev.getAddress();
                BluetoothHidRumble.ReportFormat fmt = getFormatFor(mac, vid, pid);
                if (fmt == null) {
                    return;
                }
                boolean runPrelude;
                synchronized (preludesRun) {
                    runPrelude = preludesRun.add(mac);
                }
                if (runPrelude) {
                    hid.runPrelude(dev, fmt);
                }
                hid.send(dev, fmt.build(low, high, (short) 0, (short) 0));
                int refreshMs = fmt.refreshIntervalMs();
                long until = SystemClock.uptimeMillis() + dur;
                while (rumbleSeq.get() == seq && SystemClock.uptimeMillis() < until) {
                    long wait = refreshMs > 0
                            ? Math.min(refreshMs, until - SystemClock.uptimeMillis())
                            : until - SystemClock.uptimeMillis();
                    if (wait > 0) {
                        SystemClock.sleep(wait);
                    }
                    if (refreshMs > 0 && rumbleSeq.get() == seq && SystemClock.uptimeMillis() < until) {
                        hid.send(dev, fmt.build(low, high, (short) 0, (short) 0));
                    }
                }
                if (rumbleSeq.get() == seq) {
                    hid.send(dev, fmt.build((short) 0, (short) 0, (short) 0, (short) 0));
                }
            });
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(MistrzPadaActivity.this::finish);
        }
    }
}
