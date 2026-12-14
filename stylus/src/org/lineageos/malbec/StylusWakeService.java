// SPDX-FileCopyrightText: The LineageOS Project
// SPDX-License-Identifier: Apache-2.0
package org.lineageos.malbec;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.os.UEventObserver;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Slog;
import android.view.InputDevice;

import com.android.server.SystemService;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Coordinates Lenovo's native {@code FE41} power/wake and gesture configuration
 * commands for magnetic-dock active styluses (e.g. Lenovo Tab Pen Pro 2) over
 * BLE GATT:
 * <ul>
 *   <li>Undock ({@code UEVENT_TO=PEN_FRAMEWORK}, {@code TYPE=QI}, {@code ATTACHED=0}):
 *       writes {@code {0x05, 0x05}} ({@code wake}), followed on Pen Pro 2 by
 *       configured {@code FE41} gesture/squeeze settings and in-pen haptics.</li>
 *   <li>Docked full charge ({@code ATTACHED=1}, 3 consecutive {@code CHARGING_STATE=Full}
 *       uevents): writes {@code {0x05, 0x03}} ({@code dock-sleep}) for deep sleep.</li>
 *   <li>Settings / reconnect sync: updates {@code FE41} ({@code {0x08, 0x06, mask}},
 *       {@code {0x08, 0x05, force}}) and {@code 00000000-000f-11e1-9ab4-0002a5d5c51b}
 *       haptic characteristics while the Pen Pro 2 is connected and not docked.</li>
 * </ul>
 */
public final class StylusWakeService extends SystemService {
    private static final String TAG = "MalbecStylusWake";

    private static final String PROP_ENABLE = "persist.sys.malbec.stylus_wake_enable";
    private static final String SETTING_PEN_GESTURE_MASK = "malbec_pen_gesture_mask";
    private static final String SETTING_PEN_SQUEEZE_FORCE = "malbec_pen_squeeze_force";
    private static final String SETTING_PEN_HAPTICS_ENABLE = "malbec_pen_haptics_enable";
    private static final String SETTING_PEN_HAPTIC_STYLE = "malbec_pen_haptic_style";
    private static final String SETTING_PEN_HAPTIC_SOUND = "malbec_pen_haptic_sound";
    private static final String SETTING_PEN_HAPTIC_LEVEL = "malbec_pen_haptic_level";

    private static final String UEVENT_MATCH = "UEVENT_TO=PEN_FRAMEWORK";
    private static final String ZERO_MAC = "00:00:00:00:00:00";

    private static final int PEN_VENDOR_ID = 0x17ef;
    private static final int PEN_PRODUCT_ID_PLUS = 0x617f;
    private static final int PEN_PRODUCT_ID_PRO_2 = 0x622e;
    private static final String PEN_NAME_PREFIX = "Lenovo Tab Pen";
    private static final String PEN_PRO_NAME_PREFIX = "Lenovo Tab Pen Pro";
    private static final String PEN_PLUS_NAME_PREFIX = "Lenovo Tab Pen Plus";

    private static final UUID SVC_LENOVO_PEN =
            UUID.fromString("0000fe40-cc7a-482a-984a-7f2ed5b3e512");
    private static final UUID CHAR_LENOVO_PEN_CMD =
            UUID.fromString("0000fe41-cc7a-482a-984a-7f2ed5b3e512");
    private static final byte[] PAYLOAD_WAKE = new byte[] { 0x05, 0x05 };
    private static final byte[] PAYLOAD_DOCK_SLEEP = new byte[] { 0x05, 0x03 };

    private static final UUID SVC_HAPTIC =
            UUID.fromString("00000000-000f-11e1-9ab4-0002a5d5c51b");
    private static final UUID CHAR_HAPTIC_CONTINUOUS =
            UUID.fromString("00000006-000f-11e1-9ab4-0002a5d5c51b");
    private static final UUID CHAR_HAPTIC_IMPACT =
            UUID.fromString("00000008-000f-11e1-9ab4-0002a5d5c51b");
    private static final UUID CHAR_HAPTIC_SWITCH =
            UUID.fromString("0000000e-000f-11e1-9ab4-0002a5d5c51b");
    private static final int HAPTIC_BASE_STYLE_MIN = 32;
    private static final int HAPTIC_BASE_STYLE_MAX = 36;
    private static final int HAPTIC_QUIET_OFFSET = 5;
    private static final int DEFAULT_HAPTIC_LEVEL = 5;
    private static final int IMPACT_HAPTIC_ENABLED = 3;
    private static final int IMPACT_BRUSH_CHANGE = 4;

    private static final int FULL_SLEEP_CONFIRM_COUNT = 3;
    private static final long COOLDOWN_MS = 1_500L;
    private static final long WRITE_RETRY_DELAY_MS = 200L;
    private static final long POST_WAKE_CONFIG_DELAY_MS = 150L;
    private static final long POST_NO_RESPONSE_SETTLE_MS = 300L;
    private static final long POST_IMPACT_PRE_STOP_DELAY_MS = 200L;
    private static final long POST_IMPACT_REARM_DELAY_MS = 400L;
    private static final long ACL_SYNC_DELAY_MS = 1_000L;
    private static final long BOOT_DOCK_SETTLE_MS = 2_000L;
    private static final long GATT_SESSION_TIMEOUT_MS = 5_000L;
    private static final long WAKE_LOCK_TIMEOUT_MS = 6_000L;

    private enum DockState {
        UNKNOWN,
        DOCKED,
        UNDOCKED,
    }

    private enum CommandKind {
        WAKE,
        DOCK_SLEEP,
        GESTURE_MASK,
        SQUEEZE_FORCE,
        HAPTIC_SWITCH,
        HAPTIC_STOP_FOR_IMPACT,
        HAPTIC_IMPACT,
        HAPTIC_CONTINUOUS,
    }

    private static final class Command {
        final UUID serviceUuid;
        final UUID charUuid;
        final byte[] payload;
        final String label;
        final CommandKind kind;
        final long postDelayMs;
        long hapticBatchId;

        Command(byte[] payload, String label, CommandKind kind) {
            this(SVC_LENOVO_PEN, CHAR_LENOVO_PEN_CMD, payload, label, kind, 0L);
        }

        Command(
                UUID serviceUuid,
                UUID charUuid,
                byte[] payload,
                String label,
                CommandKind kind,
                long postDelayMs) {
            this.serviceUuid = serviceUuid;
            this.charUuid = charUuid;
            this.payload = payload;
            this.label = label;
            this.kind = kind;
            this.postDelayMs = postDelayMs;
        }
    }

    private HandlerThread mThread;
    private volatile Handler mHandler;
    private PowerManager.WakeLock mWakeLock;
    private PowerManager.WakeLock mUEventWakeLock;
    private InputManager mInputManager;
    private BluetoothAdapter mAdapter;
    private ContentObserver mSettingsObserver;

    private DockState mDockState = DockState.UNKNOWN;
    private String mLastPenMac;
    private int mConsecutiveFullCount;
    private boolean mFullSleepSent;
    private long mBootCompletedMs;

    private BluetoothDevice mActiveDevice;
    private BluetoothGatt mActiveGatt;
    private boolean mServicesReady;
    private Command mActiveCmd;
    private final ArrayDeque<Command> mCommandQueue = new ArrayDeque<>();
    private long mActiveStartMs;
    private boolean mRetried;
    private boolean mWriteInFlight;
    private long mHapticBatchSeq;

    private Command mLastSentCmd;
    private long mLastSentMs = -COOLDOWN_MS;

    private final Runnable mSessionTimeoutRunnable = () -> safeRun(() -> {
        if (mActiveGatt == null) {
            return;
        }
        String mac = (mActiveDevice != null) ? anonymizeMac(mActiveDevice.getAddress()) : "null";
        String channel = (mActiveCmd != null && SVC_HAPTIC.equals(mActiveCmd.serviceUuid))
                ? "HAPTIC"
                : "FE41";
        String label = (mActiveCmd != null) ? mActiveCmd.label : "unknown";
        Slog.w(TAG, channel + " " + label + " timed out for " + mac);
        failSession();
    });

    private final Runnable mRetryWriteRunnable = () -> safeRun(() -> {
        if (mActiveGatt == null || !mServicesReady || mActiveCmd == null) {
            return;
        }
        if (!promoteSupersedingCommandIfAny(null)) {
            sendActiveWrite();
        }
    });

    private final Runnable mNextWriteRunnable = () -> safeRun(() -> {
        if (mActiveGatt == null || !mServicesReady) {
            return;
        }
        if (!promoteNextCommand()) {
            finishSession();
        }
    });

    private final Runnable mAclSyncRunnable = () -> safeRun(this::syncPenProConfigIfConnected);

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            safeRun(() -> handleBroadcast(intent));
        }
    };

    private final UEventObserver mUEventObserver = new UEventObserver() {
        @Override
        public void onUEvent(UEvent event) {
            if (event == null || !"QI".equals(event.get("TYPE"))) {
                return;
            }
            final String attached = event.get("ATTACHED");
            final String mac = event.get("MAC");
            final String chargingState = event.get("CHARGING_STATE");
            final boolean isDetach = "0".equals(attached);
            if (isDetach && mUEventWakeLock != null) {
                // Plain refcounted handoff lock bridging UEventThread -> mHandler so
                // the AP cannot re-suspend right after a Hall IRQ wakeup.
                mUEventWakeLock.acquire();
            }
            boolean posted = mHandler.post(() -> {
                try {
                    safeRun(() -> handleQiUEvent(attached, mac, chargingState));
                } finally {
                    if (isDetach && mUEventWakeLock != null) {
                        mUEventWakeLock.release();
                    }
                }
            });
            if (!posted && isDetach && mUEventWakeLock != null) {
                mUEventWakeLock.release();
            }
        }
    };

    private final BluetoothGattCallback mGattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            safeRun(() -> {
                if (gatt != mActiveGatt) {
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        try {
                            gatt.close();
                        } catch (RuntimeException ignored) {
                        }
                    }
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS
                        && newState == BluetoothProfile.STATE_CONNECTED) {
                    refreshSessionTimeout();
                    if (!gatt.discoverServices()) {
                        String macStr = (mActiveDevice != null)
                                ? anonymizeMac(mActiveDevice.getAddress())
                                : "null";
                        Slog.w(TAG, "discoverServices() returned false for " + macStr);
                        failSession();
                    }
                } else {
                    String label = (mActiveCmd != null) ? mActiveCmd.label : "unknown";
                    Slog.w(TAG, "GATT disconnected/failed before " + label
                            + " completed (status=" + status + ", state=" + newState + ")");
                    failSession();
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            safeRun(() -> {
                if (gatt != mActiveGatt) {
                    return;
                }
                String macStr = (mActiveDevice != null)
                        ? anonymizeMac(mActiveDevice.getAddress())
                        : "null";
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Slog.w(TAG, "GATT service discovery failed for " + macStr
                            + " (status=" + status + ")");
                    failSession();
                    return;
                }
                refreshSessionTimeout();
                mServicesReady = true;
                sendActiveWrite();
            });
        }

        @Override
        public void onCharacteristicWrite(
                BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            safeRun(() -> {
                if (gatt != mActiveGatt) {
                    return;
                }
                mWriteInFlight = false;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    retryOrFinish("onCharacteristicWrite status=" + status);
                    return;
                }
                Command completed = mActiveCmd;
                long now = SystemClock.elapsedRealtime();
                long elapsedMs = now - mActiveStartMs;
                String macStr = (mActiveDevice != null)
                        ? anonymizeMac(mActiveDevice.getAddress())
                        : "null";
                String channel = (completed != null && SVC_HAPTIC.equals(completed.serviceUuid))
                        ? "HAPTIC"
                        : "FE41";
                String label = (completed != null) ? completed.label : "unknown";
                Slog.i(TAG, "Sent " + channel + " " + label + " to " + macStr
                        + " in " + elapsedMs + " ms");
                mLastSentCmd = completed;
                mLastSentMs = now;

                long delayMs = (completed != null) ? completed.postDelayMs : 0L;
                if (mCommandQueue.isEmpty()
                        && (characteristic.getProperties()
                                & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                    delayMs = Math.max(delayMs, POST_NO_RESPONSE_SETTLE_MS);
                }
                if (mCommandQueue.isEmpty()) {
                    if (delayMs > 0L) {
                        // WRITE_NO_RESPONSE completes locally when queued; wait before closing GATT.
                        mActiveCmd = null;
                        refreshSessionTimeout();
                        mHandler.removeCallbacks(mNextWriteRunnable);
                        mHandler.postDelayed(mNextWriteRunnable, delayMs);
                    } else {
                        finishSession();
                    }
                    return;
                }

                Command next = mCommandQueue.peekFirst();
                if (completed != null && completed.kind == CommandKind.WAKE
                        && isConfigKind(next.kind)) {
                    delayMs = Math.max(delayMs, POST_WAKE_CONFIG_DELAY_MS);
                }
                if (delayMs > 0L) {
                    mActiveCmd = null;
                    refreshSessionTimeout();
                    mHandler.removeCallbacks(mNextWriteRunnable);
                    mHandler.postDelayed(mNextWriteRunnable, delayMs);
                } else if (!promoteNextCommand()) {
                    finishSession();
                }
            });
        }
    };

    public StylusWakeService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        // No exported binder API; coordinates dock/settings events with BLE FE41 and haptic writes.
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase != PHASE_BOOT_COMPLETED) {
            return;
        }
        mThread = new HandlerThread(TAG);
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        final long bootCompletedMs = SystemClock.elapsedRealtime();
        mHandler.post(() -> mBootCompletedMs = bootCompletedMs);

        PowerManager pm = getContext().getSystemService(PowerManager.class);
        if (pm != null) {
            mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":wake");
            mWakeLock.setReferenceCounted(false);
            mUEventWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":uevent");
            mUEventWakeLock.setReferenceCounted(true);
        }

        mInputManager = getContext().getSystemService(InputManager.class);
        BluetoothManager btManager = getContext().getSystemService(BluetoothManager.class);
        mAdapter = (btManager != null) ? btManager.getAdapter() : null;

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        getContext().registerReceiverForAllUsers(
                mReceiver, filter, null, mHandler, Context.RECEIVER_EXPORTED);

        ContentResolver cr = getContext().getContentResolver();
        mSettingsObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                safeRun(() -> onSettingsChanged(uri));
            }
        };
        for (String settingKey : new String[] {
                SETTING_PEN_GESTURE_MASK,
                SETTING_PEN_SQUEEZE_FORCE,
                SETTING_PEN_HAPTICS_ENABLE,
                SETTING_PEN_HAPTIC_STYLE,
                SETTING_PEN_HAPTIC_SOUND,
                SETTING_PEN_HAPTIC_LEVEL,
        }) {
            cr.registerContentObserver(
                    Settings.Global.getUriFor(settingKey), false, mSettingsObserver);
        }

        mUEventObserver.startObserving(UEVENT_MATCH);
        Slog.i(TAG, "Started magnetic-dock stylus wake and gesture sync observer");
    }

    @Override
    public void onUserSwitching(TargetUser from, TargetUser to) {
        if (mHandler == null || to == null) {
            return;
        }
        final int newUserId = to.getUserIdentifier();
        mHandler.post(() -> safeRun(() -> {
            Slog.i(TAG, "User switching to " + newUserId + "; resetting stylus wake session");
            mHandler.removeCallbacks(mAclSyncRunnable);
            finishSession();
            if (mDockState != DockState.DOCKED) {
                mConsecutiveFullCount = 0;
                mFullSleepSent = false;
            }
            mLastSentCmd = null;
            mLastSentMs = -COOLDOWN_MS;
        }));
    }

    private void safeRun(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            Slog.w(TAG, "Ignoring unexpected error in stylus wake handler", e);
        }
    }

    private boolean isBluetoothOn() {
        return mAdapter != null && mAdapter.getState() == BluetoothAdapter.STATE_ON;
    }

    private void acquireWakeLock() {
        if (mWakeLock != null) {
            mWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        }
    }

    private void releaseWakeLock() {
        if (mWakeLock != null && mWakeLock.isHeld()) {
            mWakeLock.release();
        }
    }

    private void handleBroadcast(Intent intent) {
        String action = intent.getAction();
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON) {
                mConsecutiveFullCount = 0;
                mFullSleepSent = false;
            } else if (state == BluetoothAdapter.STATE_OFF
                    || state == BluetoothAdapter.STATE_TURNING_OFF) {
                mHandler.removeCallbacks(mAclSyncRunnable);
                mConsecutiveFullCount = 0;
                mFullSleepSent = false;
                finishSession();
            }
            return;
        }

        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            if (mDockState == DockState.DOCKED || !isBluetoothOn()) {
                return;
            }
            BluetoothDevice dev = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (dev == null || dev.getBondState() != BluetoothDevice.BOND_BONDED
                    || !isPenProDevice(dev)) {
                return;
            }
            mHandler.removeCallbacks(mAclSyncRunnable);
            mHandler.postDelayed(mAclSyncRunnable, ACL_SYNC_DELAY_MS);
            return;
        }

        if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
            int bondState = intent.getIntExtra(
                    BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            BluetoothDevice dev = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (bondState == BluetoothDevice.BOND_BONDED) {
                if (mDockState != DockState.DOCKED && isBluetoothOn()
                        && dev != null && isPenProDevice(dev) && dev.isConnected()) {
                    mHandler.removeCallbacks(mAclSyncRunnable);
                    mHandler.postDelayed(mAclSyncRunnable, ACL_SYNC_DELAY_MS);
                }
                return;
            }
            if (bondState != BluetoothDevice.BOND_NONE) {
                return;
            }
            if (dev != null && mLastPenMac != null
                    && mLastPenMac.equalsIgnoreCase(dev.getAddress())
                    && mDockState != DockState.DOCKED) {
                mLastPenMac = null;
            }
            if (sameDevice(dev, mActiveDevice)) {
                mHandler.removeCallbacks(mAclSyncRunnable);
                finishSession();
            }
        }
    }

    private void onSettingsChanged(Uri uri) {
        if (!SystemProperties.getBoolean(PROP_ENABLE, true) || !isBluetoothOn()) {
            return;
        }
        if (mDockState == DockState.DOCKED) {
            Slog.d(TAG, "Pen docked; deferring config sync until undock");
            return;
        }
        if (mDockState == DockState.UNKNOWN) {
            long elapsedSinceBoot = SystemClock.elapsedRealtime() - mBootCompletedMs;
            if (elapsedSinceBoot >= 0 && elapsedSinceBoot < BOOT_DOCK_SETTLE_MS) {
                mHandler.removeCallbacks(mAclSyncRunnable);
                mHandler.postDelayed(mAclSyncRunnable, BOOT_DOCK_SETTLE_MS - elapsedSinceBoot);
                return;
            }
        }
        BluetoothDevice target = resolveStylusDevice();
        if (target == null || !target.isConnected() || !isPenProDevice(target)) {
            return;
        }

        String changedKey = (uri != null) ? uri.getLastPathSegment() : null;
        List<Command> cmds = new ArrayList<>();
        if (SETTING_PEN_GESTURE_MASK.equals(changedKey)) {
            addMaskCommandIfConfigured(cmds);
        } else if (SETTING_PEN_SQUEEZE_FORCE.equals(changedKey)) {
            addSqueezeForceCommandIfConfigured(cmds);
        } else if (SETTING_PEN_HAPTICS_ENABLE.equals(changedKey)) {
            addHapticConfigCommands(cmds, /* onlyIfConfigured= */ false, IMPACT_HAPTIC_ENABLED);
        } else if (SETTING_PEN_HAPTIC_STYLE.equals(changedKey)) {
            ContentResolver cr = getContext().getContentResolver();
            int wireStyle = resolveWireContinuousStyle(
                    Settings.Global.getInt(cr, SETTING_PEN_HAPTIC_STYLE, 0),
                    Settings.Global.getInt(cr, SETTING_PEN_HAPTIC_SOUND, -1));
            addHapticConfigCommands(
                    cmds,
                    /* onlyIfConfigured= */ false,
                    (wireStyle > 0) ? IMPACT_BRUSH_CHANGE : 0);
        } else if (SETTING_PEN_HAPTIC_SOUND.equals(changedKey)) {
            addHapticConfigCommands(cmds, /* onlyIfConfigured= */ false, 0);
        } else if (SETTING_PEN_HAPTIC_LEVEL.equals(changedKey)) {
            addHapticConfigCommands(cmds, /* onlyIfConfigured= */ false, IMPACT_HAPTIC_ENABLED);
        } else {
            cmds.addAll(buildPenProConfigCommands(target));
        }
        if (!cmds.isEmpty()) {
            enqueueCommands(target, cmds);
        }
    }

    private void syncPenProConfigIfConnected() {
        if (!SystemProperties.getBoolean(PROP_ENABLE, true) || !isBluetoothOn()) {
            return;
        }
        if (mDockState == DockState.DOCKED) {
            return;
        }
        BluetoothDevice target = resolveStylusDevice();
        if (target == null || !target.isConnected()) {
            return;
        }
        List<Command> cmds = buildPenProConfigCommands(target);
        if (!cmds.isEmpty()) {
            enqueueCommands(target, cmds);
        }
    }

    private void handleQiUEvent(String attached, String mac, String chargingState) {
        if ("1".equals(attached)) {
            onAttached(mac, chargingState);
        } else if ("0".equals(attached)) {
            onDetached();
        }
    }

    private void onAttached(String mac, String chargingState) {
        boolean wasDocked = (mDockState == DockState.DOCKED);
        mDockState = DockState.DOCKED;
        mHandler.removeCallbacks(mAclSyncRunnable);

        if (!TextUtils.isEmpty(mac) && !ZERO_MAC.equals(mac)) {
            String normalized = mac.toUpperCase(Locale.US);
            if (BluetoothAdapter.checkBluetoothAddress(normalized)) {
                mLastPenMac = normalized;
            }
        }

        if (!wasDocked) {
            Slog.d(TAG, "Pen docked (mac=" + anonymizeMac(mLastPenMac) + ")");
            if (mActiveGatt != null) {
                Slog.d(TAG, "Pen docked while command active; cancelling");
                finishSession();
            }
        }

        if ("Full".equalsIgnoreCase(chargingState)) {
            mConsecutiveFullCount++;
            if (mConsecutiveFullCount >= FULL_SLEEP_CONFIRM_COUNT && !mFullSleepSent) {
                if (sendDockSleep()) {
                    mFullSleepSent = true;
                } else {
                    mConsecutiveFullCount = 0;
                }
            }
        } else {
            mConsecutiveFullCount = 0;
            mFullSleepSent = false;
        }
    }

    private void onDetached() {
        if (mDockState == DockState.UNDOCKED) {
            Slog.d(TAG, "Ignoring duplicate undock uevent while already undocked");
            return;
        }
        mDockState = DockState.UNDOCKED;
        mHandler.removeCallbacks(mAclSyncRunnable);
        mConsecutiveFullCount = 0;
        mFullSleepSent = false;

        if (!SystemProperties.getBoolean(PROP_ENABLE, true)) {
            Slog.d(TAG, "Disabled via " + PROP_ENABLE + "; skipping wake");
            return;
        }
        if (!isBluetoothOn()) {
            Slog.d(TAG, "Bluetooth unavailable; skipping wake");
            return;
        }
        BluetoothDevice target = resolveStylusDevice();
        if (target == null || !target.isConnected()) {
            Slog.d(TAG, "No connected bonded stylus device found for wake (mac="
                    + anonymizeMac(mLastPenMac) + ")");
            if (target == null && mLastPenMac != null && findBondedByAddress(mLastPenMac) == null) {
                mLastPenMac = null;
            }
            return;
        }

        List<Command> cmds = new ArrayList<>(2);
        cmds.add(new Command(PAYLOAD_WAKE, "wake", CommandKind.WAKE));
        cmds.addAll(buildPenProConfigCommands(target));
        enqueueCommands(target, cmds);
    }

    private boolean sendDockSleep() {
        if (!SystemProperties.getBoolean(PROP_ENABLE, true)) {
            Slog.d(TAG, "Disabled via " + PROP_ENABLE + "; skipping dock-sleep");
            return false;
        }
        if (!isBluetoothOn()) {
            Slog.d(TAG, "Bluetooth unavailable; skipping dock-sleep");
            return false;
        }
        BluetoothDevice target = resolveStylusDevice();
        if (target == null || !target.isConnected()) {
            Slog.d(TAG, "No connected bonded stylus device found for dock-sleep (mac="
                    + anonymizeMac(mLastPenMac) + ")");
            return false;
        }
        return enqueueCommands(
                target,
                Collections.singletonList(
                        new Command(PAYLOAD_DOCK_SLEEP, "dock-sleep", CommandKind.DOCK_SLEEP)));
    }

    private List<Command> buildPenProConfigCommands(BluetoothDevice target) {
        if (!isPenProDevice(target)) {
            return Collections.emptyList();
        }
        List<Command> cmds = new ArrayList<>(4);
        addMaskCommandIfConfigured(cmds);
        addSqueezeForceCommandIfConfigured(cmds);
        addHapticConfigCommands(cmds, /* onlyIfConfigured= */ true, /* previewImpactId= */ 0);
        return cmds;
    }

    private void addMaskCommandIfConfigured(List<Command> out) {
        ContentResolver cr = getContext().getContentResolver();
        int mask = Settings.Global.getInt(cr, SETTING_PEN_GESTURE_MASK, -1);
        if (mask < 0) {
            return;
        }
        out.add(new Command(
                new byte[] { 0x08, 0x06, (byte) (mask & 0x3F) },
                "gesture-mask",
                CommandKind.GESTURE_MASK));
    }

    private void addSqueezeForceCommandIfConfigured(List<Command> out) {
        ContentResolver cr = getContext().getContentResolver();
        int force = Settings.Global.getInt(cr, SETTING_PEN_SQUEEZE_FORCE, 0);
        if (force < 1 || force > 5) {
            return;
        }
        out.add(new Command(
                new byte[] { 0x08, 0x05, (byte) force },
                "squeeze-force",
                CommandKind.SQUEEZE_FORCE));
    }

    private void addHapticConfigCommands(
            List<Command> out, boolean onlyIfConfigured, int previewImpactId) {
        ContentResolver cr = getContext().getContentResolver();
        int enableRaw = Settings.Global.getInt(cr, SETTING_PEN_HAPTICS_ENABLE, -1);
        int rawStyle = Settings.Global.getInt(cr, SETTING_PEN_HAPTIC_STYLE, 0);
        int soundRaw = Settings.Global.getInt(cr, SETTING_PEN_HAPTIC_SOUND, -1);
        int level = clampHapticLevel(
                Settings.Global.getInt(cr, SETTING_PEN_HAPTIC_LEVEL, DEFAULT_HAPTIC_LEVEL));
        int wireStyle = resolveWireContinuousStyle(rawStyle, soundRaw);
        if (onlyIfConfigured && enableRaw < 0 && wireStyle == 0) {
            return;
        }
        if (enableRaw == 0) {
            out.add(hapticContinuousStop(POST_NO_RESPONSE_SETTLE_MS));
            out.add(hapticSwitch(false));
            return;
        }
        out.add(hapticSwitch(true));
        if (previewImpactId > 0) {
            out.add(new Command(
                    SVC_HAPTIC,
                    CHAR_HAPTIC_CONTINUOUS,
                    new byte[] { 0x00, 0x00, 0x00, 0x00 },
                    "haptic-con-stop",
                    CommandKind.HAPTIC_STOP_FOR_IMPACT,
                    POST_IMPACT_PRE_STOP_DELAY_MS));
            out.add(new Command(
                    SVC_HAPTIC,
                    CHAR_HAPTIC_IMPACT,
                    new byte[] { (byte) previewImpactId, (byte) level, 0x01, 0x00, 0x00, 0x00 },
                    "haptic-preview-" + previewImpactId,
                    CommandKind.HAPTIC_IMPACT,
                    (wireStyle > 0) ? POST_IMPACT_REARM_DELAY_MS : 0L));
            if (wireStyle > 0) {
                out.add(hapticContinuous(wireStyle, level));
            }
            return;
        }
        if (wireStyle > 0) {
            out.add(hapticContinuous(wireStyle, level));
        } else {
            out.add(hapticContinuousStop(POST_NO_RESPONSE_SETTLE_MS));
        }
    }

    private static Command hapticSwitch(boolean enabled) {
        return new Command(
                SVC_HAPTIC,
                CHAR_HAPTIC_SWITCH,
                new byte[] { (byte) (enabled ? 0x01 : 0x00) },
                enabled ? "haptic-switch-on" : "haptic-switch-off",
                CommandKind.HAPTIC_SWITCH,
                0L);
    }

    private static Command hapticContinuous(int style, int level) {
        return new Command(
                SVC_HAPTIC,
                CHAR_HAPTIC_CONTINUOUS,
                new byte[] { (byte) style, (byte) level, 0x01, 0x01 },
                "haptic-con",
                CommandKind.HAPTIC_CONTINUOUS,
                POST_NO_RESPONSE_SETTLE_MS);
    }

    private static Command hapticContinuousStop(long postDelayMs) {
        return new Command(
                SVC_HAPTIC,
                CHAR_HAPTIC_CONTINUOUS,
                new byte[] { 0x00, 0x00, 0x00, 0x00 },
                "haptic-con-stop",
                CommandKind.HAPTIC_CONTINUOUS,
                postDelayMs);
    }

    private static int resolveWireContinuousStyle(int rawStyle, int soundRaw) {
        if (rawStyle >= HAPTIC_BASE_STYLE_MIN && rawStyle <= HAPTIC_BASE_STYLE_MAX) {
            return (soundRaw != 0) ? rawStyle : (rawStyle + HAPTIC_QUIET_OFFSET);
        }
        int quietMin = HAPTIC_BASE_STYLE_MIN + HAPTIC_QUIET_OFFSET;
        int quietMax = HAPTIC_BASE_STYLE_MAX + HAPTIC_QUIET_OFFSET;
        if (rawStyle >= quietMin && rawStyle <= quietMax) {
            return (soundRaw == 1) ? (rawStyle - HAPTIC_QUIET_OFFSET) : rawStyle;
        }
        return 0;
    }

    private static int clampHapticLevel(int level) {
        return Math.max(1, Math.min(5, level));
    }

    private boolean enqueueCommands(BluetoothDevice target, List<Command> commands) {
        if (commands.isEmpty()) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();

        long batchId = 0L;
        boolean hasHapticBatch = false;
        boolean allHaptic = true;
        for (Command cmd : commands) {
            if (isHapticKind(cmd.kind)) {
                if (batchId == 0L) {
                    batchId = ++mHapticBatchSeq;
                }
                cmd.hapticBatchId = batchId;
                hasHapticBatch = true;
            } else {
                allHaptic = false;
            }
        }

        if (mActiveGatt != null && sameDevice(target, mActiveDevice)) {
            Command first = commands.get(0);
            if (first.kind == CommandKind.DOCK_SLEEP) {
                if (mActiveCmd != null && mActiveCmd.kind == CommandKind.DOCK_SLEEP) {
                    return true;
                }
                if (!mServicesReady) {
                    mCommandQueue.clear();
                    mActiveCmd = first;
                    mActiveStartMs = now;
                    mRetried = false;
                    refreshSessionTimeout();
                    Slog.d(TAG, "Replaced pre-write FE41 command with dock-sleep");
                    return true;
                }
                mCommandQueue.clear();
                mCommandQueue.addLast(first);
                return true;
            }

            if (first.kind == CommandKind.WAKE) {
                removeKindsFromQueue(CommandKind.DOCK_SLEEP);
                if (!mServicesReady) {
                    if (mActiveCmd == null || mActiveCmd.kind != CommandKind.WAKE) {
                        mActiveCmd = first;
                        mActiveStartMs = now;
                        mRetried = false;
                    }
                    mCommandQueue.clear();
                    for (int i = 1; i < commands.size(); i++) {
                        upsertQueuedCommand(commands.get(i));
                    }
                    refreshSessionTimeout();
                    Slog.d(TAG, "Prepared pre-write FE41 wake + "
                            + mCommandQueue.size() + " config cmd(s)");
                    return true;
                }

                // A GATT session is already past service discovery; replace any
                // pending queue with WAKE (if not already active) + fresh config.
                mCommandQueue.clear();
                if (mActiveCmd == null || mActiveCmd.kind != CommandKind.WAKE) {
                    mCommandQueue.addLast(first);
                }
                for (int i = 1; i < commands.size(); i++) {
                    mCommandQueue.addLast(commands.get(i));
                }
                return true;
            }

            if (hasHapticBatch) {
                removeKindsFromQueue(CommandKind.HAPTIC_STOP_FOR_IMPACT);
                removeKindsFromQueue(CommandKind.HAPTIC_IMPACT);
                removeKindsFromQueue(CommandKind.HAPTIC_SWITCH);
                removeKindsFromQueue(CommandKind.HAPTIC_CONTINUOUS);
            }

            if (hasHapticBatch && allHaptic) {
                if (!mServicesReady && mActiveCmd != null && isHapticKind(mActiveCmd.kind)) {
                    mActiveCmd = commands.get(0);
                    mActiveStartMs = now;
                    mRetried = false;
                    refreshSessionTimeout();
                    for (int i = 1; i < commands.size(); i++) {
                        mCommandQueue.addLast(commands.get(i));
                    }
                } else {
                    boolean skipLeadingSwitch = mWriteInFlight
                            && mActiveCmd != null
                            && mActiveCmd.kind == CommandKind.HAPTIC_SWITCH
                            && commands.get(0).kind == CommandKind.HAPTIC_SWITCH
                            && Arrays.equals(mActiveCmd.payload, commands.get(0).payload);
                    for (int i = skipLeadingSwitch ? 1 : 0; i < commands.size(); i++) {
                        mCommandQueue.addLast(commands.get(i));
                    }
                }
                return true;
            }

            // Config commands (and any trailing haptic batch) arriving while active.
            boolean hapticHandledInline = false;
            for (Command cmd : commands) {
                if (isHapticKind(cmd.kind)) {
                    boolean skipFirstSwitch = !hapticHandledInline
                            && mWriteInFlight
                            && mActiveCmd != null
                            && mActiveCmd.kind == CommandKind.HAPTIC_SWITCH
                            && cmd.kind == CommandKind.HAPTIC_SWITCH
                            && Arrays.equals(mActiveCmd.payload, cmd.payload);
                    hapticHandledInline = true;
                    if (!skipFirstSwitch) {
                        mCommandQueue.addLast(cmd);
                    }
                } else if (!mServicesReady && mActiveCmd != null && mActiveCmd.kind == cmd.kind) {
                    mActiveCmd = cmd;
                    mActiveStartMs = now;
                    mRetried = false;
                    refreshSessionTimeout();
                } else if (mWriteInFlight && mActiveCmd != null && mActiveCmd.kind == cmd.kind
                        && Arrays.equals(mActiveCmd.payload, cmd.payload)) {
                    removeKindsFromQueue(cmd.kind);
                } else {
                    upsertQueuedCommand(cmd);
                }
            }
            return true;
        }

        if (commands.size() == 1) {
            Command only = commands.get(0);
            if (only.kind != CommandKind.HAPTIC_IMPACT
                    && only.kind != CommandKind.HAPTIC_STOP_FOR_IMPACT
                    && mLastSentCmd != null
                    && only.kind == mLastSentCmd.kind
                    && Arrays.equals(only.payload, mLastSentCmd.payload)
                    && (now - mLastSentMs) < COOLDOWN_MS) {
                Slog.d(TAG, "Within cooldown; skipping " + only.label);
                return false;
            }
        }

        finishSession();

        String macStr = anonymizeMac(target.getAddress());
        Command first = commands.get(0);
        String firstChannel = SVC_HAPTIC.equals(first.serviceUuid) ? "HAPTIC" : "FE41";
        Slog.i(TAG, "Sending " + firstChannel + " " + first.label + " ("
                + formatHex(first.payload) + ") to " + macStr);

        BluetoothGatt gatt = target.connectGatt(
                getContext(),
                false,
                mGattCallback,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK,
                mHandler);
        if (gatt == null) {
            Slog.w(TAG, "connectGatt() returned null for " + macStr);
            return false;
        }
        mActiveGatt = gatt;
        mActiveDevice = target;
        mActiveCmd = first;
        mCommandQueue.clear();
        for (int i = 1; i < commands.size(); i++) {
            mCommandQueue.addLast(commands.get(i));
        }
        mActiveStartMs = now;
        mRetried = false;
        mWriteInFlight = false;
        mServicesReady = false;
        refreshSessionTimeout();
        return true;
    }

    private void refreshSessionTimeout() {
        acquireWakeLock();
        if (mHandler != null) {
            mHandler.removeCallbacks(mSessionTimeoutRunnable);
            mHandler.postDelayed(mSessionTimeoutRunnable, GATT_SESSION_TIMEOUT_MS);
        }
    }

    private void removeKindsFromQueue(CommandKind kind) {
        Iterator<Command> it = mCommandQueue.iterator();
        while (it.hasNext()) {
            if (it.next().kind == kind) {
                it.remove();
            }
        }
    }

    private void upsertQueuedCommand(Command cmd) {
        removeKindsFromQueue(cmd.kind);
        mCommandQueue.addLast(cmd);
    }

    private boolean hasQueuedKind(CommandKind kind) {
        for (Command cmd : mCommandQueue) {
            if (cmd.kind == kind) {
                return true;
            }
        }
        return false;
    }

    private boolean hasQueuedHapticFromOtherBatch(long batchId) {
        for (Command cmd : mCommandQueue) {
            if (isHapticKind(cmd.kind) && cmd.hapticBatchId != batchId) {
                return true;
            }
        }
        return false;
    }

    private Command pollQueuedByKind(CommandKind kind) {
        Iterator<Command> it = mCommandQueue.iterator();
        while (it.hasNext()) {
            Command cmd = it.next();
            if (cmd.kind == kind) {
                it.remove();
                return cmd;
            }
        }
        return null;
    }

    private boolean replaceWithQueuedConfigIfSuperseded(String failureReason) {
        if (mActiveGatt == null || !mServicesReady
                || mActiveCmd == null || !isConfigKind(mActiveCmd.kind)
                || isHapticKind(mActiveCmd.kind)) {
            return false;
        }
        Command newer = pollQueuedByKind(mActiveCmd.kind);
        if (newer == null) {
            return false;
        }
        if (failureReason != null) {
            Slog.w(TAG, "FE41 " + mActiveCmd.label + " failed (" + failureReason
                    + "); replacing with newer queued " + newer.label);
        }
        mActiveCmd = newer;
        mActiveStartMs = SystemClock.elapsedRealtime();
        mRetried = false;
        refreshSessionTimeout();
        sendActiveWrite();
        return true;
    }

    private boolean promoteSupersedingCommandIfAny(String reason) {
        if (mActiveGatt == null || !mServicesReady || mActiveCmd == null) {
            return false;
        }
        String label = mActiveCmd.label;
        String channel = SVC_HAPTIC.equals(mActiveCmd.serviceUuid) ? "HAPTIC" : "FE41";
        if (mActiveCmd.kind != CommandKind.DOCK_SLEEP
                && promoteFromKind(CommandKind.DOCK_SLEEP, channel, label, reason)) {
            return true;
        }
        if (mActiveCmd.kind != CommandKind.WAKE
                && promoteFromKind(CommandKind.WAKE, channel, label, reason)) {
            return true;
        }
        if (replaceWithQueuedConfigIfSuperseded(reason)) {
            return true;
        }
        if (isHapticKind(mActiveCmd.kind) && mActiveCmd.hapticBatchId > 0L
                && hasQueuedHapticFromOtherBatch(mActiveCmd.hapticBatchId)) {
            Iterator<Command> it = mCommandQueue.iterator();
            while (it.hasNext()) {
                if (it.next().hapticBatchId == mActiveCmd.hapticBatchId) {
                    it.remove();
                }
            }
            String detail = (reason != null) ? " (" + reason + ")" : "";
            Slog.w(TAG, channel + " " + label + " superseded" + detail + "; promoting queued work");
            if (!promoteNextCommand()) {
                finishSession();
            }
            return true;
        }
        return false;
    }

    private boolean promoteFromKind(
            CommandKind targetKind, String channel, String failedLabel, String reason) {
        if (!hasQueuedKind(targetKind)) {
            return false;
        }
        while (!mCommandQueue.isEmpty() && mCommandQueue.peekFirst().kind != targetKind) {
            mCommandQueue.pollFirst();
        }
        if (mCommandQueue.isEmpty()) {
            return false;
        }
        String detail = (reason != null) ? " (" + reason + ")" : "";
        Slog.w(TAG, channel + " " + failedLabel + " failed" + detail
                + "; promoting queued " + targetKind);
        if (!promoteNextCommand()) {
            finishSession();
        }
        return true;
    }

    private void sendActiveWrite() {
        while (mActiveGatt != null && mServicesReady) {
            if (mActiveCmd == null) {
                mActiveCmd = mCommandQueue.pollFirst();
                if (mActiveCmd == null) {
                    finishSession();
                    return;
                }
                mActiveStartMs = SystemClock.elapsedRealtime();
                mRetried = false;
                refreshSessionTimeout();
            }
            BluetoothGattService svc = mActiveGatt.getService(mActiveCmd.serviceUuid);
            BluetoothGattCharacteristic ch =
                    (svc != null) ? svc.getCharacteristic(mActiveCmd.charUuid) : null;
            if (ch == null) {
                String macStr = (mActiveDevice != null)
                        ? anonymizeMac(mActiveDevice.getAddress())
                        : "null";
                Slog.w(TAG, "Stylus " + macStr + " does not expose "
                        + mActiveCmd.label + "; skipping");
                mActiveCmd = null;
                continue;
            }
            int writeType = ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            mWriteInFlight = true;
            final int rc;
            try {
                rc = mActiveGatt.writeCharacteristic(ch, mActiveCmd.payload, writeType);
            } catch (RuntimeException e) {
                mWriteInFlight = false;
                Slog.w(TAG, "writeCharacteristic threw for " + mActiveCmd.label, e);
                failSession();
                return;
            }
            if (rc != BluetoothStatusCodes.SUCCESS) {
                mWriteInFlight = false;
                retryOrFinish("writeCharacteristic rc=" + rc);
            }
            return;
        }
    }

    private boolean promoteNextCommand() {
        Command next = mCommandQueue.pollFirst();
        if (next == null) {
            return false;
        }
        mActiveCmd = next;
        mActiveStartMs = SystemClock.elapsedRealtime();
        mRetried = false;
        refreshSessionTimeout();
        sendActiveWrite();
        return true;
    }

    private void retryOrFinish(String reason) {
        if (promoteSupersedingCommandIfAny(reason)) {
            return;
        }
        String label = (mActiveCmd != null) ? mActiveCmd.label : "unknown";
        String channel = (mActiveCmd != null && SVC_HAPTIC.equals(mActiveCmd.serviceUuid))
                ? "HAPTIC"
                : "FE41";
        if (!mRetried && mActiveGatt != null && mServicesReady && mActiveCmd != null) {
            mRetried = true;
            Slog.w(TAG, channel + " " + label + " write failed (" + reason
                    + "); retrying in " + WRITE_RETRY_DELAY_MS + " ms");
            mHandler.postDelayed(mRetryWriteRunnable, WRITE_RETRY_DELAY_MS);
        } else {
            String macStr = (mActiveDevice != null)
                    ? anonymizeMac(mActiveDevice.getAddress())
                    : "null";
            Slog.w(TAG, channel + " " + label + " failed for " + macStr + " (" + reason + ")");
            failSession();
        }
    }

    private void failSession() {
        boolean wasDockSleep = (mActiveCmd != null && mActiveCmd.kind == CommandKind.DOCK_SLEEP)
                || hasQueuedKind(CommandKind.DOCK_SLEEP);
        BluetoothDevice device = mActiveDevice;
        List<Command> recovery = extractFromWake(mCommandQueue);
        finishSession();
        if (wasDockSleep) {
            mConsecutiveFullCount = 0;
            mFullSleepSent = false;
        }
        if (!recovery.isEmpty() && isBluetoothOn()) {
            BluetoothDevice target = (device != null && device.isConnected())
                    ? device
                    : resolveStylusDevice();
            if (target != null && target.isConnected()) {
                enqueueCommands(target, recovery);
            }
        }
    }

    private static List<Command> extractFromWake(ArrayDeque<Command> queue) {
        if (queue.isEmpty()) {
            return Collections.emptyList();
        }
        List<Command> out = new ArrayList<>();
        boolean foundWake = false;
        for (Command cmd : queue) {
            if (cmd.kind == CommandKind.WAKE) {
                foundWake = true;
            }
            if (foundWake) {
                out.add(cmd);
            }
        }
        return out;
    }

    private void finishSession() {
        if (mHandler != null) {
            mHandler.removeCallbacks(mSessionTimeoutRunnable);
            mHandler.removeCallbacks(mRetryWriteRunnable);
            mHandler.removeCallbacks(mNextWriteRunnable);
        }
        BluetoothGatt g = mActiveGatt;
        mActiveGatt = null;
        if (g != null) {
            try {
                g.disconnect();
            } catch (RuntimeException ignored) {
            }
            try {
                g.close();
            } catch (RuntimeException ignored) {
            }
        }
        mServicesReady = false;
        mActiveDevice = null;
        mActiveCmd = null;
        mCommandQueue.clear();
        mRetried = false;
        mWriteInFlight = false;
        releaseWakeLock();
    }

    private boolean isPenProDevice(BluetoothDevice device) {
        if (device == null) {
            return false;
        }
        String address = device.getAddress();
        if (mInputManager != null && !TextUtils.isEmpty(address)) {
            for (int id : mInputManager.getInputDeviceIds()) {
                InputDevice input = mInputManager.getInputDevice(id);
                if (input == null || input.getVendorId() != PEN_VENDOR_ID) {
                    continue;
                }
                if (!address.equalsIgnoreCase(input.getBluetoothAddress())) {
                    continue;
                }
                int pid = input.getProductId();
                if (pid == PEN_PRODUCT_ID_PRO_2) {
                    return true;
                }
                if (pid == PEN_PRODUCT_ID_PLUS) {
                    return false;
                }
            }
        }
        String name = device.getName();
        if (name == null) {
            return false;
        }
        if (name.regionMatches(true, 0, PEN_PLUS_NAME_PREFIX, 0, PEN_PLUS_NAME_PREFIX.length())) {
            return false;
        }
        return name.regionMatches(true, 0, PEN_PRO_NAME_PREFIX, 0, PEN_PRO_NAME_PREFIX.length());
    }

    private BluetoothDevice resolveStylusDevice() {
        if (mLastPenMac != null) {
            // Qi dock reported the exact BT MAC; never fall through if unbonded.
            return findBondedByAddress(mLastPenMac);
        }
        Set<BluetoothDevice> bonded = mAdapter.getBondedDevices();
        if (bonded == null || bonded.isEmpty()) {
            return null;
        }

        Set<String> pro2Addrs = new HashSet<>();
        Set<String> plusAddrs = new HashSet<>();
        collectConnectedPenInputAddresses(pro2Addrs, plusAddrs);

        BluetoothDevice best = null;
        int bestPriority = -1;
        for (BluetoothDevice device : bonded) {
            if (device == null || TextUtils.isEmpty(device.getAddress())) {
                continue;
            }
            String upper = device.getAddress().toUpperCase(Locale.US);
            if (plusAddrs.contains(upper)) {
                continue;
            }
            if (!device.isConnected()) {
                continue;
            }
            int priority = -1;
            if (pro2Addrs.contains(upper)) {
                priority = 3;
            } else {
                String name = device.getName();
                if (name != null && name.regionMatches(
                        true, 0, PEN_PLUS_NAME_PREFIX, 0, PEN_PLUS_NAME_PREFIX.length())) {
                    continue;
                }
                if (name != null && name.regionMatches(
                        true, 0, PEN_PRO_NAME_PREFIX, 0, PEN_PRO_NAME_PREFIX.length())) {
                    priority = 2;
                } else if (isStylusDevice(device)) {
                    priority = 1;
                }
            }
            if (priority >= 0 && (best == null
                    || priority > bestPriority
                    || (priority == bestPriority
                            && upper.compareTo(best.getAddress().toUpperCase(Locale.US)) < 0))) {
                best = device;
                bestPriority = priority;
            }
        }
        return best;
    }

    private void collectConnectedPenInputAddresses(Set<String> pro2Addrs, Set<String> plusAddrs) {
        if (mInputManager == null) {
            return;
        }
        for (int id : mInputManager.getInputDeviceIds()) {
            InputDevice input = mInputManager.getInputDevice(id);
            if (input == null || input.getVendorId() != PEN_VENDOR_ID) {
                continue;
            }
            String btAddr = input.getBluetoothAddress();
            if (TextUtils.isEmpty(btAddr)) {
                continue;
            }
            String upper = btAddr.toUpperCase(Locale.US);
            int pid = input.getProductId();
            if (pid == PEN_PRODUCT_ID_PRO_2) {
                pro2Addrs.add(upper);
            } else if (pid == PEN_PRODUCT_ID_PLUS) {
                plusAddrs.add(upper);
            }
        }
    }

    private BluetoothDevice findBondedByAddress(String mac) {
        if (mAdapter == null || TextUtils.isEmpty(mac)) {
            return null;
        }
        Set<BluetoothDevice> bonded = mAdapter.getBondedDevices();
        if (bonded == null) {
            return null;
        }
        for (BluetoothDevice device : bonded) {
            if (mac.equalsIgnoreCase(device.getAddress())) {
                return device;
            }
        }
        return null;
    }

    private static boolean isConfigKind(CommandKind kind) {
        return kind == CommandKind.GESTURE_MASK
                || kind == CommandKind.SQUEEZE_FORCE
                || kind == CommandKind.HAPTIC_SWITCH
                || kind == CommandKind.HAPTIC_CONTINUOUS;
    }

    private static boolean isHapticKind(CommandKind kind) {
        return kind == CommandKind.HAPTIC_SWITCH
                || kind == CommandKind.HAPTIC_STOP_FOR_IMPACT
                || kind == CommandKind.HAPTIC_IMPACT
                || kind == CommandKind.HAPTIC_CONTINUOUS;
    }

    private static boolean isStylusDevice(BluetoothDevice device) {
        byte[] meta = device.getMetadata(BluetoothDevice.METADATA_DEVICE_TYPE);
        if (meta != null && BluetoothDevice.DEVICE_TYPE_STYLUS.equals(
                new String(meta, StandardCharsets.UTF_8))) {
            return true;
        }
        String name = device.getName();
        return name != null && name.regionMatches(
                true, 0, PEN_NAME_PREFIX, 0, PEN_NAME_PREFIX.length());
    }

    private static String anonymizeMac(String mac) {
        if (TextUtils.isEmpty(mac) || mac.length() < 8) {
            return "null";
        }
        return "XX:XX:XX:XX:" + mac.substring(mac.length() - 5);
    }

    private static String formatHex(byte[] cmd) {
        if (cmd == null || cmd.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmd.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format(Locale.US, "%02x", cmd[i] & 0xFF));
        }
        return sb.toString();
    }

    private static boolean sameDevice(BluetoothDevice a, BluetoothDevice b) {
        return a != null && b != null && TextUtils.equals(a.getAddress(), b.getAddress());
    }
}
