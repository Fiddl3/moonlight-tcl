package com.limelight.binding.input;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.BatteryState;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;

import com.limelight.LimeLog;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.ui.BatteryDrawable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Monitors ALL gamepads attached while the app's own screens are up (before a stream), with live charge
 * for the header status strip. Reads from every available source without blocking the main thread:
 * 1) Android 14 InputDevice.getBatteryState() (runs on background HandlerThread)
 * 2) Hidden BluetoothDevice.getBatteryLevel() + ACTION_BATTERY_LEVEL_CHANGED broadcast
 * 3) Bluetooth HID Host GET_REPORT (DualSense 0x31, DualShock 4 0x11, Xbox Classic 0x04)
 * 4) Bluetooth HCI snoop raw reports (8BitDo Ultimate 3, DualSense, DualShock 4, Switch Pro/Joy-Con)
 * 5) Bluetooth GATT Battery Service 0x180F (Xbox BLE and other LE pads)
 * 6) Moonlight USB driver (MenuUsbGamepads)
 *
 * Main thread owns entries/order/publish; start() in onResume, stop() in onPause.
 */
public final class GamepadBatteryMonitor implements InputManager.InputDeviceListener {
    public static final class Entry {
        /** Negative for a USB pad held by the app's own driver (MenuUsbGamepads) */
        public final int deviceId;
        public String name;
        public int vendorId;
        public int productId;
        public int percent = BatteryDrawable.LEVEL_UNKNOWN;
        public boolean charging;
        boolean chargingKnown;
        boolean hidPreludeSent;
        BluetoothDevice btDevice;
        BluetoothGattBattery battery;
        /** The charge comes from the pad's raw reports; the charge byte last seen there, -1 before the first */
        boolean rawReports;
        volatile int rawStatus = -1;
        long attachedAtMs;
        int provisionalPercent = -1;
        int chargeCeilingPercent = -1;

        Entry(int deviceId) {
            this.deviceId = deviceId;
        }
    }

    public interface Listener {
        /** Main thread; the list is in order of appearance. */
        void onGamepadsChanged(List<Entry> gamepads);
    }

    /** The gamepad test screen: every raw report of a pad read from the packet log, on the reader thread. */
    public interface RawReportTap {
        void onRawReport(int deviceId, byte[] buffer, int offset, int length);
    }

    private volatile RawReportTap rawReportTap;

    public void setRawReportTap(RawReportTap tap) {
        rawReportTap = tap;
    }

    private static final String ACTION_BT_BATTERY_LEVEL_CHANGED =
            "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED";
    private static final String EXTRA_BT_BATTERY_LEVEL =
            "android.bluetooth.device.extra.BATTERY_LEVEL";

    private static final long BATTERY_SETTLE_MS = 6000;
    private static final long INITIAL_POLL_DELAY_MS = 1500;
    private static final long REFRESH_MS = 60_000;
    private static final int CHARGE_DROP_PERCENT = 2;

    private final Context context;
    private final Listener listener;
    private final InputManager inputManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private HandlerThread bgThread;
    private Handler bgHandler;
    private final SparseArray<Entry> entries = new SparseArray<>();
    private final List<Entry> order = new ArrayList<>();
    private BluetoothHidRumble bluetooth;
    private boolean running;
    private boolean btReceiverRegistered;

    // Raw reports from the Bluetooth packet log; idle when the TV keeps none
    private BluetoothSnoopReader snoop;
    private final CopyOnWriteArrayList<Entry> rawEntries = new CopyOnWriteArrayList<>();
    private final SparseArray<Entry> rawLinks = new SparseArray<>();
    private long rawBindTriedAtMs;

    private final BroadcastReceiver btBatteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (!ACTION_BT_BATTERY_LEVEL_CHANGED.equals(intent.getAction())) {
                return;
            }
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            int level = intent.getIntExtra(EXTRA_BT_BATTERY_LEVEL, -1);
            if (device != null && level >= 0 && level <= 100) {
                handler.post(() -> onSystemBatteryReading(device, level));
            }
        }
    };

    private final BluetoothSnoopReader.Listener snoopListener = new BluetoothSnoopReader.Listener() {
        @Override
        public void onHidInputReport(int aclHandle, byte[] buffer, int offset, int length) {
            if (length <= 0) {
                return;
            }
            int reportId = buffer[offset] & 0xFF;
            boolean is8BitDo = EightBitDoReport.matches(buffer, offset, length);
            boolean isKnownHid = reportId == BluetoothHidRumble.DUALSENSE_BT_INPUT_REPORT_ID
                    || reportId == BluetoothHidRumble.DUALSHOCK4_BT_INPUT_REPORT_ID
                    || reportId == BluetoothHidRumble.SWITCH_BT_INPUT_REPORT_ID;
            if (!is8BitDo && !isKnownHid) {
                return;
            }
            Entry entry = rawLinks.get(aclHandle);
            if (entry == null || !rawEntries.contains(entry)) {
                entry = bindRawLink(aclHandle);
                if (entry == null) {
                    return;
                }
            }
            if (is8BitDo && EightBitDoReport.isSupportedPad(entry.vendorId, entry.productId)) {
                RawReportTap tap = rawReportTap;
                if (tap != null) {
                    tap.onRawReport(entry.deviceId, buffer, offset, length);
                }
                final int status = EightBitDoReport.batteryStatus(buffer, offset);
                if (status != entry.rawStatus) {
                    entry.rawStatus = status;
                    final Entry target = entry;
                    handler.post(() -> onRawStatus(target, status));
                }
            }
            else if (isKnownHid) {
                BluetoothHidRumble.BatteryInfo info = BluetoothHidRumble.parseHidBatteryForPad(
                        entry.vendorId, entry.productId, buffer, offset, length);
                if (info != null && info.rawStatus != entry.rawStatus) {
                    entry.rawStatus = info.rawStatus;
                    final Entry target = entry;
                    final int pct = info.percentage & 0xFF;
                    final boolean charging = info.state == MoonBridge.LI_BATTERY_STATE_CHARGING
                            || info.state == MoonBridge.LI_BATTERY_STATE_FULL;
                    if (pct <= 100) {
                        handler.post(() -> applyReading(target, pct, charging, true));
                    }
                }
            }
        }

        @Override
        public void onLinkDown(int aclHandle) {
            rawLinks.remove(aclHandle);
        }
    };

    private final Runnable usbPadsChanged = this::publish;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            pollAllSystemAndHidBatteries();
            for (Entry entry : order) {
                if (entry.battery != null) {
                    entry.battery.refresh();
                }
            }
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    private final BluetoothGattBattery.Listener batteryListener = new BluetoothGattBattery.Listener() {
        @Override
        public void onBatteryLevel(BluetoothDevice device, int percent) {
            handler.post(() -> onLevel(device, percent));
        }

        @Override
        public void onChargerConnected(BluetoothDevice device) {
            handler.post(() -> onCharger(device));
        }
    };

    public GamepadBatteryMonitor(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.inputManager = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;

        bgThread = new HandlerThread("GamepadBatteryMonitor");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());

        try {
            context.registerReceiver(btBatteryReceiver, new IntentFilter(ACTION_BT_BATTERY_LEVEL_CHANGED),
                    Context.RECEIVER_EXPORTED);
            btReceiverRegistered = true;
        } catch (Throwable t) {
            LimeLog.warning("Gamepad strip: failed to register BT battery receiver: " + t);
        }

        bluetooth = BluetoothHidRumble.openIfAvailable(context);
        if (bluetooth != null) {
            bluetooth.setReportListener(this::onHidReport);
            bluetooth.setReadyListener(() -> handler.post(this::onBluetoothHidReady));
        }

        // Idle while the TV keeps no Bluetooth packet log
        snoop = new BluetoothSnoopReader(snoopListener);
        snoop.start();

        for (int id : inputManager.getInputDeviceIds()) {
            InputDevice dev = inputManager.getInputDevice(id);
            if (dev != null && ControllerHandler.isAnnouncedGamepad(dev)) {
                add(dev, false);
            }
        }
        inputManager.registerInputDeviceListener(this, handler);
        com.limelight.binding.input.driver.MenuUsbGamepads.addObserver(usbPadsChanged);

        pollAllSystemAndHidBatteries();
        handler.postDelayed(this::pollAllSystemAndHidBatteries, INITIAL_POLL_DELAY_MS);
        handler.postDelayed(refreshRunnable, REFRESH_MS);
        publish();
    }

    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        inputManager.unregisterInputDeviceListener(this);
        com.limelight.binding.input.driver.MenuUsbGamepads.removeObserver(usbPadsChanged);
        handler.removeCallbacksAndMessages(null);
        if (btReceiverRegistered) {
            btReceiverRegistered = false;
            try {
                context.unregisterReceiver(btBatteryReceiver);
            } catch (Throwable ignored) {
            }
        }
        if (snoop != null) {
            snoop.close();
            snoop = null;
        }
        rawEntries.clear();
        rawLinks.clear();
        for (Entry entry : order) {
            if (entry.battery != null) {
                entry.battery.close();
            }
        }
        entries.clear();
        order.clear();
        if (bluetooth != null) {
            bluetooth.setReportListener(null);
            bluetooth.setReadyListener(null);
            bluetooth.close();
            bluetooth = null;
        }
        if (bgHandler != null) {
            bgHandler.removeCallbacksAndMessages(null);
            bgHandler = null;
        }
        if (bgThread != null) {
            bgThread.quitSafely();
            bgThread = null;
        }
    }

    private void onBluetoothHidReady() {
        if (!running) {
            return;
        }
        if (bluetooth != null) {
            for (Entry entry : order) {
                if (entry.btDevice == null) {
                    InputDevice dev = inputManager.getInputDevice(entry.deviceId);
                    if (dev != null) {
                        entry.btDevice = bluetooth.resolve(dev);
                        if (entry.btDevice != null) {
                            setupBatterySourcesForBtDevice(entry);
                        }
                    }
                }
            }
        }
        pollAllSystemAndHidBatteries();
    }

    private void setupBatterySourcesForBtDevice(Entry entry) {
        if (entry.btDevice == null) {
            return;
        }
        if (entry.battery == null && entry.btDevice.getType() != BluetoothDevice.DEVICE_TYPE_CLASSIC) {
            entry.battery = new BluetoothGattBattery(context, entry.btDevice, batteryListener);
            entry.battery.refresh();
        }
        boolean supportsRawSnoop = EightBitDoReport.isSupportedPad(entry.vendorId, entry.productId)
                || BluetoothHidRumble.isDualSense(entry.vendorId, entry.productId)
                || BluetoothHidRumble.isDualShock4(entry.vendorId, entry.productId)
                || BluetoothHidRumble.isSwitch(entry.vendorId, entry.productId);
        if (snoop != null && supportsRawSnoop && !entry.rawReports) {
            entry.rawReports = true;
            rawEntries.add(entry);
        }
    }

    private void add(InputDevice dev, boolean justAttached) {
        Entry entry = new Entry(dev.getId());
        entry.name = dev.getName();
        entry.vendorId = dev.getVendorId();
        entry.productId = dev.getProductId();
        entry.attachedAtMs = justAttached ? SystemClock.uptimeMillis() : 0;
        entry.btDevice = bluetooth != null ? bluetooth.resolve(dev) : null;
        setupBatterySourcesForBtDevice(entry);
        if (entry.battery != null && justAttached) {
            handler.postDelayed(entry.battery::refresh, BATTERY_SETTLE_MS);
        }
        entries.put(dev.getId(), entry);
        order.add(entry);
        if (justAttached) {
            schedulePoll(entry);
            handler.postDelayed(() -> schedulePoll(entry), INITIAL_POLL_DELAY_MS);
        }
        LimeLog.info("Gamepad strip: " + dev.getName() + " (" + dev.getId() + ", "
                + String.format("%04x:%04x", entry.vendorId, entry.productId) + ")"
                + (entry.battery != null ? ", GATT" : "")
                + (entry.rawReports ? ", snoop/HID" : "")
                + (entry.btDevice != null ? ", BT resolved" : ", no BT device"));
    }

    private void pollAllSystemAndHidBatteries() {
        if (!running) {
            return;
        }
        for (Entry entry : order) {
            schedulePoll(entry);
        }
    }

    private void schedulePoll(Entry entry) {
        Handler bg = bgHandler;
        if (!running || bg == null || entry == null) {
            return;
        }
        bg.post(() -> pollPadBattery(entry));
    }

    // Background thread only: Binder calls (getBatteryState, getBatteryLevel, HID GET_REPORT) never touch UI thread
    private void pollPadBattery(Entry entry) {
        if (!running) {
            return;
        }
        int deviceId = entry.deviceId;
        int vendorId = entry.vendorId;
        int productId = entry.productId;
        BluetoothDevice bt = entry.btDevice;

        // 1) Android 14 InputDevice.getBatteryState()
        try {
            InputDevice dev = inputManager.getInputDevice(deviceId);
            if (dev != null) {
                BatteryState bs = dev.getBatteryState();
                if (bs.isPresent()) {
                    float cap = bs.getCapacity();
                    if (!Float.isNaN(cap)) {
                        int pct = Math.max(0, Math.min(100, Math.round(cap * 100f)));
                        int status = bs.getStatus();
                        boolean charging = status == BatteryState.STATUS_CHARGING
                                || status == BatteryState.STATUS_FULL;
                        boolean statusKnown = status != BatteryState.STATUS_UNKNOWN;
                        handler.post(() -> applyReading(entry, pct, charging, statusKnown));
                    }
                }
            }
        } catch (Throwable t) {
            LimeLog.debug("Gamepad strip: getBatteryState failed for " + deviceId + ": " + t);
        }

        // 2) Hidden BluetoothDevice.getBatteryLevel()
        if (bt != null) {
            int btLevel = BluetoothHidRumble.getBluetoothBatteryLevel(bt);
            if (btLevel >= 0 && btLevel <= 100) {
                handler.post(() -> applyReading(entry, btLevel, entry.charging, false));
            }
        }

        // 3) Bluetooth HID Host GET_REPORT
        BluetoothHidRumble hid = bluetooth;
        if (hid != null && hid.isReady() && bt != null) {
            if (BluetoothHidRumble.isDualSense(vendorId, productId)) {
                if (!entry.hidPreludeSent) {
                    entry.hidPreludeSent = true;
                    hid.requestFeatureReport(bt, BluetoothHidRumble.DUALSENSE_BT_FEATURE_CALIBRATION_ID);
                }
                hid.requestInputReport(bt, BluetoothHidRumble.DUALSENSE_BT_INPUT_REPORT_ID, 78);
            }
            else if (BluetoothHidRumble.isDualShock4(vendorId, productId)) {
                if (!entry.hidPreludeSent) {
                    entry.hidPreludeSent = true;
                    hid.requestFeatureReport(bt, BluetoothHidRumble.DUALSHOCK4_BT_FEATURE_CALIBRATION_ID);
                }
                hid.requestInputReport(bt, BluetoothHidRumble.DUALSHOCK4_BT_INPUT_REPORT_ID, 78);
            }
            else if (bt.getType() == BluetoothDevice.DEVICE_TYPE_CLASSIC
                    && BluetoothHidRumble.reportFormatFor(vendorId, productId) == BluetoothHidRumble.XBOX_03) {
                hid.requestInputReport(bt, BluetoothHidRumble.XBOX_BATTERY_REPORT_ID, 64);
            }
        }
    }

    private void onHidReport(BluetoothDevice device, byte[] report) {
        if (!running || device == null || report == null) {
            return;
        }
        handler.post(() -> {
            if (!running) {
                return;
            }
            Entry entry = entryFor(device);
            if (entry == null) {
                return;
            }
            BluetoothHidRumble.BatteryInfo info = BluetoothHidRumble.parseHidBatteryForPad(
                    entry.vendorId, entry.productId, report, 0, report.length);
            if (info == null) {
                return;
            }
            int pct = info.percentage & 0xFF;
            if (pct > 100) {
                return;
            }
            boolean charging = info.state == MoonBridge.LI_BATTERY_STATE_CHARGING
                    || info.state == MoonBridge.LI_BATTERY_STATE_FULL;
            applyReading(entry, pct, charging, true);
        });
    }

    private void onSystemBatteryReading(BluetoothDevice device, int percent) {
        Entry entry = running ? entryFor(device) : null;
        if (entry != null) {
            applyReading(entry, percent, entry.charging, false);
        }
    }

    private void applyReading(Entry entry, int percent, boolean charging, boolean chargingKnown) {
        if (!running || entries.get(entry.deviceId) != entry) {
            return;
        }
        if (percent < 0 || percent > 100) {
            return;
        }
        boolean nextCharging = chargingKnown ? charging : (entry.chargingKnown && entry.charging);
        boolean changed = entry.percent != percent || entry.charging != nextCharging;
        if (chargingKnown) {
            entry.chargingKnown = true;
        }
        entry.percent = percent;
        entry.charging = nextCharging;
        if (changed) {
            publish();
        }
    }

    // Reader thread. Which pad sends over this link: by address when the link came up while the reader listened,
    // otherwise the one pad of that kind that has no link yet.
    private Entry bindRawLink(int aclHandle) {
        long now = SystemClock.uptimeMillis();
        BluetoothSnoopReader reader = snoop;
        if (reader == null || now - rawBindTriedAtMs < 500) {
            return null;
        }
        rawBindTriedAtMs = now;
        rawLinks.remove(aclHandle);
        String address = reader.addressOf(aclHandle);
        Entry match = null;
        int candidates = 0;
        for (Entry entry : rawEntries) {
            BluetoothDevice device = entry.btDevice;
            if (address != null && device != null) {
                if (address.equalsIgnoreCase(device.getAddress())) {
                    match = entry;
                    candidates = 1;
                    break;
                }
            }
            else if (rawLinks.indexOfValue(entry) < 0) {
                match = entry;
                candidates++;
            }
        }
        if (candidates != 1) {
            return null;
        }
        rawLinks.put(aclHandle, match);
        return match;
    }

    private void onRawStatus(Entry entry, int status) {
        int percent = EightBitDoReport.batteryPercent(status);
        if (!running || percent < 0 || entries.get(entry.deviceId) != entry) {
            return;
        }
        if (!EightBitDoReport.batteryTrusted(android.preference.PreferenceManager.getDefaultSharedPreferences(context), status)) {
            return;
        }
        boolean charging = (status & 0x80) != 0;
        applyReading(entry, percent, charging, true);
    }

    private Entry entryFor(BluetoothDevice device) {
        for (Entry entry : order) {
            if (entry.btDevice != null && device.getAddress().equals(entry.btDevice.getAddress())) {
                return entry;
            }
        }
        return null;
    }

    private void onLevel(BluetoothDevice device, int percent) {
        Entry entry = running ? entryFor(device) : null;
        if (entry == null) {
            return;
        }
        if (entry.attachedAtMs != 0) {
            boolean settled = SystemClock.uptimeMillis() - entry.attachedAtMs >= BATTERY_SETTLE_MS
                    || (entry.provisionalPercent >= 0 && percent != entry.provisionalPercent);
            if (!settled) {
                entry.provisionalPercent = percent;
                return;
            }
            entry.attachedAtMs = 0;
        }
        if (entry.charging) {
            if (percent > entry.chargeCeilingPercent) {
                entry.chargeCeilingPercent = percent;
            }
            else if (percent <= entry.chargeCeilingPercent - CHARGE_DROP_PERCENT) {
                entry.charging = false;
            }
        }
        if (entry.percent != percent) {
            entry.percent = percent;
            publish();
        }
    }

    private void onCharger(BluetoothDevice device) {
        Entry entry = running ? entryFor(device) : null;
        if (entry == null) {
            return;
        }
        entry.charging = true;
        entry.chargingKnown = true;
        entry.chargeCeilingPercent = Math.max(entry.chargeCeilingPercent, entry.percent);
        publish();
    }

    private void publish() {
        if (!running) {
            return;
        }
        List<Entry> all = new ArrayList<>(order);
        for (com.limelight.binding.input.driver.MenuUsbGamepads.Pad pad : com.limelight.binding.input.driver.MenuUsbGamepads.getPads()) {
            Entry entry = new Entry(-1 - pad.controllerId);
            entry.name = pad.name;
            entry.vendorId = pad.vendorId;
            entry.productId = pad.productId;
            entry.percent = pad.percent;
            entry.charging = pad.charging;
            all.add(entry);
        }
        listener.onGamepadsChanged(all);
    }

    @Override
    public void onInputDeviceAdded(int deviceId) {
        InputDevice dev = running ? inputManager.getInputDevice(deviceId) : null;
        if (dev == null || entries.get(deviceId) != null || !ControllerHandler.isAnnouncedGamepad(dev)) {
            return;
        }
        add(dev, true);
        publish();
    }

    @Override
    public void onInputDeviceRemoved(int deviceId) {
        Entry entry = entries.get(deviceId);
        if (entry == null) {
            return;
        }
        if (entry.battery != null) {
            entry.battery.close();
        }
        rawEntries.remove(entry);
        entries.remove(deviceId);
        order.remove(entry);
        publish();
    }

    @Override
    public void onInputDeviceChanged(int deviceId) {
        // Same pad, same battery client: nothing to redo
    }
}
