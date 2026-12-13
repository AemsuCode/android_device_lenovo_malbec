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
 *       {@code {0x08, 0x06, mask}} and {@code {0x08, 0x05, force}} if configured.</li>
 *   <li>Docked full charge ({@code ATTACHED=1}, 3 consecutive {@code CHARGING_STATE=Full}
 *       uevents): writes {@code {0x05, 0x03}} ({@code dock-sleep}) for deep sleep.</li>
 *   <li>Settings / reconnect sync: updates {@code {0x08, 0x06, mask}} and
 *       {@code {0x08, 0x05, force}} while the Pen Pro 2 is connected and not docked.</li>
 * </ul>
 */
public final class StylusWakeService extends SystemService {
    private static final String TAG = "MalbecStylusWake";

    private static final String PROP_ENABLE = "persist.sys.malbec.stylus_wake_enable";
    private static final String SETTING_PEN_GESTURE_MASK = "malbec_pen_gesture_mask";
    private static final String SETTING_PEN_SQUEEZE_FORCE = "malbec_pen_squeeze_force";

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

    private static final int FULL_SLEEP_CONFIRM_COUNT = 3;
    private static final long COOLDOWN_MS = 1_500L;
    private static final long WRITE_RETRY_DELAY_MS = 200L;
    private static final long POST_WAKE_CONFIG_DELAY_MS = 150L;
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
    }

    private static final class Command {
        final byte[] payload;
        final String label;
        final CommandKind kind;

        Command(byte[] payload, String label, CommandKind kind) {
            this.payload = payload;
            this.label = label;
            this.kind = kind;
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
    private BluetoothGattCharacteristic mActiveChar;
    private Command mActiveCmd;
    private final ArrayDeque<Command> mCommandQueue = new ArrayDeque<>();
    private long mActiveStartMs;
    private boolean mRetried;
    private boolean mWriteInFlight;

    private Command mLastSentCmd;
    private long mLastSentMs = -COOLDOWN_MS;

    private final Runnable mSessionTimeoutRunnable = () -> safeRun(() -> {
        if (mActiveGatt == null) {
            return;
        }
        String mac = (mActiveDevice != null) ? anonymizeMac(mActiveDevice.getAddress()) : "null";
        String label = (mActiveCmd != null) ? mActiveCmd.label : "unknown";
        Slog.w(TAG, "FE41 " + label + " timed out for " + mac);
        failSession();
    });

    private final Runnable mRetryWriteRunnable = () -> safeRun(() -> {
        if (mActiveGatt == null || mActiveChar == null || mActiveCmd == null) {
            return;
        }
        if (hasQueuedWake()) {
            promoteNextCommand();
        } else if (!replaceWithQueuedConfigIfSuperseded(null)) {
            sendActiveWrite();
        }
    });

    private final Runnable mNextWriteRunnable = () -> safeRun(() -> {
        if (mActiveGatt == null || mActiveChar == null) {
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
                BluetoothGattService svc = gatt.getService(SVC_LENOVO_PEN);
                BluetoothGattCharacteristic ch =
                        (svc != null) ? svc.getCharacteristic(CHAR_LENOVO_PEN_CMD) : null;
                if (ch == null) {
                    Slog.w(TAG, "Stylus " + macStr + " does not expose FE40/FE41; skipping");
                    finishSession();
                    return;
                }
                mActiveChar = ch;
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
                long now = SystemClock.elapsedRealtime();
                long elapsedMs = now - mActiveStartMs;
                String macStr = (mActiveDevice != null)
                        ? anonymizeMac(mActiveDevice.getAddress())
                        : "null";
                String label = (mActiveCmd != null) ? mActiveCmd.label : "unknown";
                Slog.i(TAG, "Sent FE41 " + label + " to " + macStr + " in " + elapsedMs + " ms");
                mLastSentCmd = mActiveCmd;
                mLastSentMs = now;

                if (mCommandQueue.isEmpty()) {
                    finishSession();
                    return;
                }

                Command next = mCommandQueue.peekFirst();
                long delayMs = 0L;
                if (mActiveCmd != null && mActiveCmd.kind == CommandKind.WAKE
                        && isConfigKind(next.kind)) {
                    delayMs = POST_WAKE_CONFIG_DELAY_MS;
                }
                if (delayMs > 0L) {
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
        // No exported binder API; coordinates dock/settings events with BLE FE41 writes.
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
            Slog.d(TAG, "Pen docked; deferring gesture config sync until undock");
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
        List<Command> cmds = new ArrayList<>(2);
        if (SETTING_PEN_GESTURE_MASK.equals(changedKey)) {
            addMaskCommandIfConfigured(cmds);
        } else if (SETTING_PEN_SQUEEZE_FORCE.equals(changedKey)) {
            addSqueezeForceCommandIfConfigured(cmds);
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
        List<Command> cmds = new ArrayList<>(2);
        addMaskCommandIfConfigured(cmds);
        addSqueezeForceCommandIfConfigured(cmds);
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

    private boolean enqueueCommands(BluetoothDevice target, List<Command> commands) {
        if (commands.isEmpty()) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();

        if (mActiveGatt != null && sameDevice(target, mActiveDevice)) {
            Command first = commands.get(0);
            if (first.kind == CommandKind.DOCK_SLEEP) {
                if (mActiveCmd != null && mActiveCmd.kind == CommandKind.DOCK_SLEEP) {
                    return true;
                }
                if (mActiveChar == null) {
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
                if (mActiveChar == null) {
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

                // A GATT session is already past service discovery; enqueue WAKE if needed,
                // then upsert trailing config commands cleanly.
                if (mActiveCmd == null || mActiveCmd.kind != CommandKind.WAKE) {
                    removeKindsFromQueue(CommandKind.WAKE);
                    mCommandQueue.addFirst(first);
                }
                for (int i = 1; i < commands.size(); i++) {
                    upsertQueuedCommand(commands.get(i));
                }
                return true;
            }

            // Config commands arriving while a session is active on this pen.
            for (Command cmd : commands) {
                if (mActiveChar == null && mActiveCmd != null && mActiveCmd.kind == cmd.kind) {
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
            if (mLastSentCmd != null && Arrays.equals(only.payload, mLastSentCmd.payload)
                    && (now - mLastSentMs) < COOLDOWN_MS) {
                Slog.d(TAG, "Within cooldown; skipping " + only.label);
                return false;
            }
        }

        finishSession();

        Command first = commands.get(0);
        Slog.i(TAG, "Sending FE41 " + first.label + " (" + formatHex(first.payload) + ") to "
                + target.getAnonymizedAddress());

        BluetoothGatt gatt = target.connectGatt(
                getContext(),
                false,
                mGattCallback,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK,
                mHandler);
        if (gatt == null) {
            Slog.w(TAG, "connectGatt() returned null for " + target.getAnonymizedAddress());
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

    private boolean hasQueuedWake() {
        for (Command cmd : mCommandQueue) {
            if (cmd.kind == CommandKind.WAKE) {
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
        if (mActiveGatt == null || mActiveChar == null
                || mActiveCmd == null || !isConfigKind(mActiveCmd.kind)) {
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

    private void sendActiveWrite() {
        if (mActiveGatt == null || mActiveChar == null || mActiveCmd == null) {
            return;
        }
        mWriteInFlight = true;
        final int rc;
        try {
            rc = mActiveGatt.writeCharacteristic(
                    mActiveChar, mActiveCmd.payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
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
        String label = (mActiveCmd != null) ? mActiveCmd.label : "unknown";
        if (hasQueuedWake() && mActiveGatt != null && mActiveChar != null) {
            while (!mCommandQueue.isEmpty() && mCommandQueue.peekFirst().kind != CommandKind.WAKE) {
                mCommandQueue.pollFirst();
            }
            if (!mCommandQueue.isEmpty()) {
                Slog.w(TAG, "FE41 " + label + " failed (" + reason + "); promoting queued wake");
                promoteNextCommand();
                return;
            }
        }
        if (replaceWithQueuedConfigIfSuperseded(reason)) {
            return;
        }
        if (!mRetried && mActiveGatt != null && mActiveChar != null && mActiveCmd != null) {
            mRetried = true;
            Slog.w(TAG, "FE41 " + label + " write failed (" + reason
                    + "); retrying in " + WRITE_RETRY_DELAY_MS + " ms");
            mHandler.postDelayed(mRetryWriteRunnable, WRITE_RETRY_DELAY_MS);
        } else {
            String macStr = (mActiveDevice != null)
                    ? anonymizeMac(mActiveDevice.getAddress())
                    : "null";
            Slog.w(TAG, "FE41 " + label + " failed for " + macStr + " (" + reason + ")");
            failSession();
        }
    }

    private void failSession() {
        boolean wasDockSleep = (mActiveCmd != null && mActiveCmd.kind == CommandKind.DOCK_SLEEP);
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
        mActiveChar = null;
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
                || kind == CommandKind.SQUEEZE_FORCE;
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
