package com.gamepad.rate;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;

/** All GATT commands/callbacks run on one worker. The Activity handles permission requests. */
@SuppressLint("MissingPermission")
final class BleGattClient {
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private final Context context;
    private final PacketRateSession session;
    private final HandlerThread thread = new HandlerThread("ble-gatt-receiver");
    private final Handler worker;
    private BluetoothGatt gatt;
    private BluetoothDevice target;
    private String restoreIdentity;
    private boolean reconnecting;
    private long restoreCommand;
    private int setupRetries;
    private long retryDelayMs;
    private Runnable retry;
    private final List<Channel> channels = new ArrayList<>();
    private Channel selected, requested;
    private BluetoothGattDescriptor pendingDescriptor;
    private boolean connected, busy, ready, disabling;
    private String deviceName = "尚未选择 BLE 设备";
    private String status = "未连接";
    private String services = "连接后自动发现";
    private Runnable timeout;
    private volatile State state;
    private volatile boolean foreground;
    private long recordingCommand; // Guarded by the session monitor, including queued start requests.
    private String address = "", simpleName = "", bondState = "unknown", deviceType = "unknown";
    private long connectedNs = -1, mtuNs = -1, phyNs = -1, rssiNs = -1;
    private int mtu, txPhy, rxPhy;
    private Integer rssi;
    private String mtuStatus = "not_reported", phyStatus = "not_read", rssiStatus = "not_read";
    private String phySource = "not_observed";
    private final BleConnectionParameters connectionParameters = new BleConnectionParameters();
    private String infoStatus = "未连接";
    private static final int INFO_NONE = 0, INFO_RSSI = 1, INFO_PHY = 2, INFO_MTU = 3;
    private int infoOperation;
    private boolean selectAfterInfo;
    private Runnable infoTimeout;

    BleGattClient(Context context, PacketRateSession session) {
        this.context = context.getApplicationContext();
        this.session = session;
        thread.start();
        worker = new Handler(thread.getLooper());
        publish();
    }

    State state() { return state; }

    void foreground(boolean value) {
        foreground = value;
        if (!value) stop("窗口失去焦点，测试已停止");
    }

    void stop(String reason) {
        synchronized (session) {
            recordingCommand++;
            session.stop(reason, SystemClock.elapsedRealtimeNanos());
        }
        worker.post(this::cancelStaleRecovery);
    }

    void pause() {
        synchronized (session) {
            recordingCommand++;
            session.pause(SystemClock.elapsedRealtimeNanos());
        }
        worker.post(this::cancelStaleRecovery);
    }

    void connect(BluetoothDevice device) {
        connectDevice(device, null);
    }

    void connectRemembered(BluetoothDevice device, String identity) {
        connectDevice(device, identity == null ? "" : identity);
    }

    private void connectDevice(BluetoothDevice device, String identity) {
        stop("切换设备，测试停止");
        worker.post(() -> {
            closeInternal("切换设备，测试停止");
            resetLinkInfo();
            target = device;
            restoreIdentity = identity;
            services = "正在连接，稍后自动发现服务";
            session.channelChanged();
            try {
                String name = device.getName();
                simpleName = name == null || name.isEmpty() ? "未命名设备" : name;
                address = device.getAddress();
                deviceName = simpleName + "\n" + address;
                readDeviceInfo(device);
                status = "建立本 App 的 GATT 连接…";
                busy = true;
                // API 26+ supplies a worker Handler; UI redraws do not run in this callback queue.
                gatt = openGatt(false);
                if (gatt == null) { closeInternal("无法创建 GATT 客户端"); return; }
                armTimeout("连接超时，请确认设备支持 BLE 且仍可连接");
                publish();
            } catch (SecurityException exception) {
                closeInternal("蓝牙连接权限不可用，请重新授权");
            } catch (IllegalArgumentException | IllegalStateException exception) {
                closeInternal("连接失败：" + exception.getMessage());
            }
        });
    }

    private BluetoothGatt openGatt(boolean autoConnect) {
        return target.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, worker);
    }

    void select(Channel choice) {
        worker.post(() -> {
            if (!connected || busy || reconnecting || infoOperation != INFO_NONE || !channels.contains(choice)
                    || (ready && selected == choice)) return;
            subscribe(choice, false);
        });
    }

    private void subscribe(Channel choice, boolean keepRecording) {
        if (!keepRecording) session.channelChanged();
        ready = false;
        requested = choice;
        busy = true;
        status = "正在订阅 " + requested.mode;
        if (selected != null) {
            disabling = true;
            writeCccd(selected.characteristic.getDescriptor(CCCD), BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
        } else enableRequested();
    }

    void start(int seconds) {
        synchronized (session) {
            long command = ++recordingCommand;
            worker.post(() -> {
                synchronized (session) {
                    if (command != recordingCommand || !foreground || !ready || selected == null
                            || busy || infoOperation != INFO_NONE || !connected || session.isRecording()) return;
                    if (session.isPaused()) session.resume(SystemClock.elapsedRealtimeNanos());
                    else session.start(SystemClock.elapsedRealtimeNanos(), seconds, deviceName, selected.label,
                            new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(new Date()),
                            connectionMetadata(SystemClock.elapsedRealtimeNanos()));
                }
            });
        }
    }

    void disconnect(String reason) {
        // Stop recording immediately, even if the worker has callbacks queued.
        stop(reason);
        worker.post(() -> closeInternal(reason));
    }

    void destroy() {
        session.stop("页面关闭", SystemClock.elapsedRealtimeNanos());
        worker.post(() -> {
            closeInternal("页面关闭");
            thread.quitSafely();
        });
    }

    // Read diagnostics only on demand/once before auto-start, never poll during a rate measurement.
    void refreshLinkInfo() { worker.post(() -> refreshLinkInfoInternal(false)); }

    void requestMtu(int value) {
        if (value < 23 || value > 517) return;
        worker.post(() -> {
            if (!connected || busy || infoOperation != INFO_NONE || session.isRecording()) return;
            selectAfterInfo = false;
            infoOperation = INFO_MTU;
            infoStatus = "等待 MTU 协商结果";
            mtuStatus = "request_pending";
            publish();
            try {
                if (!gatt.requestMtu(value)) { mtuStatus = "request_rejected"; finishInfo("MTU 请求未被接受"); return; }
                armInfoTimeout(INFO_MTU);
            } catch (SecurityException error) { closeInternal("蓝牙连接权限已撤销"); }
            catch (IllegalStateException error) { mtuStatus = "request_failed"; finishInfo("MTU 请求失败"); }
        });
    }

    private void resetLinkInfo() {
        deviceName = "尚未选择 BLE 设备";
        address = simpleName = "";
        bondState = deviceType = "unknown";
        resetMeasurements();
    }

    private void resetMeasurements() {
        connectedNs = mtuNs = phyNs = rssiNs = -1;
        mtu = txPhy = rxPhy = 0; rssi = null;
        mtuStatus = "not_reported"; phyStatus = rssiStatus = "not_read";
        phySource = "not_observed";
        connectionParameters.reset();
        infoStatus = "等待连接";
    }

    private void readDeviceInfo(BluetoothDevice device) {
        int bond = device.getBondState(), type = device.getType();
        bondState = bond == BluetoothDevice.BOND_BONDED ? "bonded"
                : bond == BluetoothDevice.BOND_BONDING ? "bonding" : "not_bonded";
        deviceType = type == BluetoothDevice.DEVICE_TYPE_LE ? "LE"
                : type == BluetoothDevice.DEVICE_TYPE_DUAL ? "dual"
                : type == BluetoothDevice.DEVICE_TYPE_CLASSIC ? "classic" : "unknown";
    }

    private void refreshLinkInfoInternal(boolean autoSelect) {
        if (!connected || busy || infoOperation != INFO_NONE || session.isRecording()) return;
        selectAfterInfo = autoSelect;
        infoOperation = INFO_RSSI;
        infoStatus = "读取连接信息…";
        try {
            readDeviceInfo(gatt.getDevice());
            rssiStatus = "read_pending";
            publish();
            if (gatt.readRemoteRssi()) armInfoTimeout(INFO_RSSI);
            else { rssiStatus = "read_rejected"; readPhy(); }
        } catch (SecurityException error) { closeInternal("蓝牙连接权限已撤销"); }
        catch (IllegalStateException error) { rssiStatus = "read_failed"; finishInfo("连接信息读取失败"); }
    }

    private void readPhy() {
        cancelInfoTimeout();
        if (!connected || gatt == null) { finishInfo("连接已断开"); return; }
        infoOperation = INFO_PHY;
        phyStatus = "read_pending";
        publish();
        try { gatt.readPhy(); armInfoTimeout(INFO_PHY); }
        catch (SecurityException error) { closeInternal("蓝牙连接权限已撤销"); }
        catch (IllegalStateException error) { phyStatus = "read_failed"; finishInfo("PHY 读取失败"); }
    }

    private void armInfoTimeout(int operation) {
        cancelInfoTimeout();
        infoTimeout = () -> {
            if (infoOperation != operation) return;
            if (operation == INFO_RSSI) { rssiStatus = "timeout"; readPhy(); }
            else {
                if (operation == INFO_PHY) phyStatus = "timeout"; else mtuStatus = "timeout";
                finishInfo("部分参数未返回，保留最后确认值");
            }
        };
        worker.postDelayed(infoTimeout, 3000);
    }

    private void cancelInfoTimeout() {
        if (infoTimeout != null) worker.removeCallbacks(infoTimeout);
        infoTimeout = null;
    }

    private void finishInfo(String message) {
        cancelInfoTimeout();
        infoOperation = INFO_NONE;
        infoStatus = message;
        boolean selectNext = selectAfterInfo;
        selectAfterInfo = false;
        if (selectNext && connected && !busy) {
            if (reconnecting && cancelStaleRecovery()) return;
            if (restoreIdentity != null) {
                Channel choice = uniqueMatch(channels, restoreIdentity);
                if (choice != null) {
                    subscribe(choice, reconnecting);
                    return;
                }
                String reason = "原通道不存在或无法唯一识别，请重新选择接收通道";
                restoreIdentity = null;
                if (reconnecting) { session.stop(reason, SystemClock.elapsedRealtimeNanos()); reconnecting = false; }
                status = reason;
            } else if (channels.size() == 1) {
                subscribe(channels.get(0), false);
                return;
            }
        }
        publish();
    }

    private void enableRequested() {
        disabling = false;
        if (requested == null || gatt == null) { closeInternal("数据通道已失效，请重新连接"); return; }
        try {
            if (!gatt.setCharacteristicNotification(requested.characteristic, true)) {
                subscriptionFailed("系统无法注册该数据通道");
                return;
            }
            byte[] value = requested.indicate ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            writeCccd(requested.characteristic.getDescriptor(CCCD), value);
        } catch (SecurityException exception) {
            closeInternal("蓝牙连接权限已撤销");
        } catch (IllegalStateException exception) {
            setupFailed("系统暂时无法注册该数据通道，请重试");
        }
    }

    private void writeCccd(BluetoothGattDescriptor descriptor, byte[] value) {
        if (descriptor == null || gatt == null) { subscriptionFailed("没有标准 CCCD，无法开启通知"); return; }
        pendingDescriptor = descriptor;
        publish();
        try {
            boolean accepted;
            if (Build.VERSION.SDK_INT >= 33) {
                accepted = gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS;
            } else {
                descriptor.setValue(value);
                accepted = gatt.writeDescriptor(descriptor);
            }
            if (!accepted) { subscriptionFailed("订阅请求未被系统接受，请重试或重新连接"); return; }
            armTimeout("订阅响应超时，已关闭本 App 的连接，请重连");
        } catch (SecurityException exception) {
            closeInternal("蓝牙连接权限已撤销");
        } catch (IllegalArgumentException | IllegalStateException exception) {
            subscriptionFailed("订阅失败：" + exception.getMessage());
        }
    }

    private void subscriptionFailed(String message) {
        cancelTimeout();
        if (disabling) { closeInternal("旧通道关闭失败；" + message); return; }
        if (gatt != null && requested != null) {
            try { gatt.setCharacteristicNotification(requested.characteristic, false); }
            catch (SecurityException | IllegalStateException ignored) { /* The registration is already unavailable. */ }
        }
        pendingDescriptor = null;
        selected = requested = null;
        if (reconnecting) session.stop(message, SystemClock.elapsedRealtimeNanos());
        reconnecting = false;
        restoreIdentity = null;
        ready = busy = false;
        status = message;
        publish();
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int result, int newState) {
            if (source != gatt) return;
            if (result != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                linkLost("GATT 已断开，状态码 " + result);
                return;
            }
            if (newState != BluetoothProfile.STATE_CONNECTED) return;
            if (connected) return;
            cancelTimeout();
            connected = true;
            connectedNs = SystemClock.elapsedRealtimeNanos();
            busy = true;
            status = "连接成功，正在自动发现服务与特征…";
            publish();
            try {
                if (!source.discoverServices()) { setupFailed("服务发现请求未被接受，请重连"); return; }
                armTimeout("服务发现超时，请重新连接");
            } catch (SecurityException exception) { closeInternal("蓝牙连接权限已撤销"); }
            catch (IllegalStateException exception) { setupFailed("蓝牙连接暂不可用，请重连"); }
        }

        @Override public void onServicesDiscovered(BluetoothGatt source, int result) {
            if (source != gatt) return;
            cancelTimeout();
            if (result != BluetoothGatt.GATT_SUCCESS) { setupFailed("服务发现失败，状态码 " + result); return; }
            channels.clear();
            StringBuilder text = new StringBuilder();
            for (BluetoothGattService service : source.getServices()) {
                text.append("服务 ").append(service.getUuid()).append(" #").append(service.getInstanceId()).append('\n');
                for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                    int properties = characteristic.getProperties();
                    text.append("  特征 ").append(characteristic.getUuid()).append(" #")
                            .append(characteristic.getInstanceId()).append('\n')
                            .append("  ").append(propertiesText(properties)).append('\n');
                    boolean notify = (properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                    boolean indicate = (properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                    if (notify || indicate) {
                        if (characteristic.getDescriptor(CCCD) == null) text.append("  缺少 CCCD，不能订阅\n");
                        else channels.add(new Channel(characteristic, !notify && indicate));
                    }
                }
                text.append('\n');
            }
            services = text.length() == 0 ? "设备没有返回可见 GATT 服务" : text.toString();
            busy = false;
            status = channels.isEmpty() ? "无可用通道" : "发现 " + channels.size() + " 个通道";
            publish();
            refreshLinkInfoInternal(true);
        }

        @Override public void onMtuChanged(BluetoothGatt source, int value, int result) {
            if (source != gatt || !connected) return;
            boolean valid = result == BluetoothGatt.GATT_SUCCESS && value >= 23 && value <= 517;
            if (valid) {
                mtu = value; mtuNs = SystemClock.elapsedRealtimeNanos(); mtuStatus = "confirmed_callback";
            } else mtuStatus = result == BluetoothGatt.GATT_SUCCESS ? "invalid_callback_value" : "callback_failed_" + result;
            if (infoOperation == INFO_MTU) finishInfo(valid ? "MTU 已更新" : "MTU 协商失败，保留最后确认值");
            else publish();
        }

        // SDK 35 omits this method, so deliberately no @Override or hidden super call.
        // Some system versions dispatch it anyway. Missing callbacks leave values unknown.
        // Keep its exact signature in proguard-rules.pro for builds that enable shrinking.
        public void onConnectionUpdated(BluetoothGatt source, int interval, int latency,
                                        int supervisionTimeout, int result) {
            if (source != gatt || !connected) return;
            connectionParameters.onCallback(interval, latency, supervisionTimeout, result,
                    SystemClock.elapsedRealtimeNanos());
            publish();
        }

        @Override public void onReadRemoteRssi(BluetoothGatt source, int value, int result) {
            if (source != gatt || !connected) return;
            if (result == BluetoothGatt.GATT_SUCCESS && value >= -127 && value <= 20) {
                rssi = value; rssiNs = SystemClock.elapsedRealtimeNanos(); rssiStatus = "confirmed_callback";
            } else rssiStatus = result == BluetoothGatt.GATT_SUCCESS ? "invalid_callback_value" : "callback_failed_" + result;
            if (infoOperation == INFO_RSSI) readPhy(); else publish();
        }

        @Override public void onPhyRead(BluetoothGatt source, int tx, int rx, int result) {
            if (source != gatt || !connected) return;
            updatePhy(tx, rx, result, "onPhyRead");
            if (infoOperation == INFO_PHY) finishInfo("连接信息读取结束"); else publish();
        }

        @Override public void onPhyUpdate(BluetoothGatt source, int tx, int rx, int result) {
            if (source != gatt || !connected) return;
            updatePhy(tx, rx, result, "onPhyUpdate");
            publish();
        }

        @Override public void onDescriptorWrite(BluetoothGatt source, BluetoothGattDescriptor descriptor, int result) {
            if (source != gatt || descriptor != pendingDescriptor) return;
            cancelTimeout();
            pendingDescriptor = null;
            if (result != BluetoothGatt.GATT_SUCCESS) {
                subscriptionFailed("订阅失败，GATT 状态码 " + result + "；可能需要系统配对或设备授权");
                return;
            }
            if (disabling) {
                try { source.setCharacteristicNotification(selected.characteristic, false); }
                catch (SecurityException exception) { closeInternal("蓝牙连接权限已撤销"); return; }
                selected = null;
                enableRequested();
            } else {
                selected = requested;
                requested = null;
                busy = false;
                ready = true;
                if (reconnecting) {
                    synchronized (session) {
                        if (cancelStaleRecovery()) return;
                        long now = SystemClock.elapsedRealtimeNanos();
                        session.updateConnection(connectionMetadata(now));
                        session.resume(now);
                    }
                    reconnecting = false;
                }
                restoreIdentity = null;
                status = "已订阅 " + selected.mode + "，等待设备数据";
                publish();
                BleLastTarget.remember(context, state);
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value) {
            long timestamp = SystemClock.elapsedRealtimeNanos();
            receive(source, characteristic, value, timestamp);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic characteristic) {
            long timestamp = SystemClock.elapsedRealtimeNanos();
            // Android 13+ uses the memory-safe overload above; never count both callbacks.
            if (Build.VERSION.SDK_INT < 33) {
                byte[] value = characteristic.getValue();
                receive(source, characteristic, value == null ? new byte[0] : value, timestamp);
            }
        }

        @Override public void onServiceChanged(BluetoothGatt source) {
            if (source == gatt) linkLost("设备服务表发生变化");
        }
    };

    private void receive(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value, long timestamp) {
        if (source != gatt || !ready || selected == null || !selected.key.equals(keyOf(characteristic))) return;
        // Only the chosen characteristic contributes to the rate; no UI work or hex formatting here.
        session.accept(timestamp, value);
    }

    private void armTimeout(String message) {
        cancelTimeout();
        timeout = () -> setupFailed(message);
        worker.postDelayed(timeout, 15_000);
    }

    private void cancelTimeout() {
        if (timeout != null) worker.removeCallbacks(timeout);
        timeout = null;
    }

    // A link loss splits the recording into segments so offline time and unfinished reports
    // never count toward the next connection. Only a live measurement arms recovery.
    private void linkLost(String reason) {
        if (!reconnecting) {
            synchronized (session) {
                if (!session.isRecording() || !ready || selected == null || !foreground) {
                    closeInternal(reason);
                    return;
                }
                session.pause(SystemClock.elapsedRealtimeNanos());
                if (!session.isPaused()) { closeInternal(reason); return; } // Timed test already ended.
                restoreCommand = recordingCommand;
            }
            restoreIdentity = uniqueMatch(channels, selected.identity) == null ? "" : selected.identity;
            reconnecting = true;
            retryDelayMs = 1000;
            setupRetries = 0;
        }
        scheduleReconnect();
    }

    private void setupFailed(String reason) {
        // One fresh service table resolves transient discovery/response failures.
        if (reconnecting && setupRetries++ == 0) scheduleReconnect();
        else closeInternal(reason);
    }

    private boolean cancelStaleRecovery() {
        synchronized (session) {
            if (!reconnecting || (restoreCommand == recordingCommand && foreground && session.isPaused())) return false;
        }
        closeInternal("已取消自动重连");
        return true;
    }

    private void scheduleReconnect() {
        releaseGatt();
        selected = null;
        channels.clear();
        services = "重连后重新发现服务";
        resetMeasurements();
        if (cancelStaleRecovery()) return;
        busy = true;
        status = "等待原手柄重连";
        publish();
        retry = this::reconnect;
        worker.postDelayed(retry, retryDelayMs);
        retryDelayMs = Math.min(30_000L, retryDelayMs * 2);
    }

    private void reconnect() {
        retry = null;
        if (!reconnecting || cancelStaleRecovery()) return;
        try {
            gatt = openGatt(true);
            if (gatt == null) { scheduleReconnect(); return; }
            // Renew an abandoned GATT registration after a controller restart.
            timeout = this::scheduleReconnect;
            worker.postDelayed(timeout, 60_000);
        } catch (SecurityException denied) {
            closeInternal("蓝牙连接权限不可用，请重新授权");
        } catch (IllegalStateException adapterUnavailable) {
            scheduleReconnect();
        } catch (IllegalArgumentException invalidDevice) {
            closeInternal("原设备无法连接，请重新选择");
        }
    }

    private void releaseGatt() {
        if (retry != null) worker.removeCallbacks(retry);
        retry = null;
        cancelTimeout();
        cancelInfoTimeout();
        infoOperation = INFO_NONE; selectAfterInfo = false;
        BluetoothGatt old = gatt;
        gatt = null; // Invalidate stale callbacks before closing the old client.
        connected = busy = ready = disabling = false;
        pendingDescriptor = null;
        requested = null;
        if (old != null) {
            try { old.disconnect(); } catch (SecurityException | IllegalStateException ignored) { }
            try { old.close(); } catch (SecurityException | IllegalStateException ignored) { }
        }
    }

    private void closeInternal(String reason) {
        releaseGatt();
        reconnecting = false;
        restoreIdentity = null;
        target = null;
        selected = null;
        channels.clear();
        services = "已断开，连接后重新发现";
        session.stop(reason, SystemClock.elapsedRealtimeNanos());
        status = reason;
        infoStatus = "连接已关闭；以下为最后确认值";
        publish();
    }

    private void publish() {
        if (!reconnecting) session.updateConnection(connectionMetadata(SystemClock.elapsedRealtimeNanos()));
        state = new State(deviceName, status, services, connectionDetails(), address, connected,
                busy || infoOperation != INFO_NONE || reconnecting, ready, reconnecting, selected,
                Collections.unmodifiableList(new ArrayList<>(channels)));
    }

    private void updatePhy(int tx, int rx, int result, String source) {
        if (result == BluetoothGatt.GATT_SUCCESS && tx > 0 && rx > 0) {
            txPhy = tx; rxPhy = rx; phyNs = SystemClock.elapsedRealtimeNanos(); phyStatus = "confirmed_callback";
            phySource = source;
        } else phyStatus = result == BluetoothGatt.GATT_SUCCESS ? "invalid_callback_value" : "callback_failed_" + result;
    }

    private static String phy(int value) {
        return value == BluetoothDevice.PHY_LE_1M ? "LE 1M" : value == BluetoothDevice.PHY_LE_2M ? "LE 2M"
                : value == BluetoothDevice.PHY_LE_CODED ? "LE Coded" : value == 0 ? "未读取" : "未知类型 " + value;
    }

    private String connectionDetails() {
        String bond = bondState.equals("bonded") ? "已配对" : bondState.equals("bonding") ? "配对中"
                : bondState.equals("not_bonded") ? "未配对" : "未知";
        return "本 App GATT：" + (connected ? "已连接" : "未连接") + " · " + bond + "\n类型：" + deviceType
                + "\nATT MTU：" + (mtu == 0 ? "未上报" : mtu + " 字节（回调确认）")
                + "\nPHY TX / RX：" + phy(txPhy) + " / " + phy(rxPhy)
                + "\nRSSI：" + (rssi == null ? "未读取" : rssi + " dBm（最近读取）")
                + "\n" + connectionParametersDetails()
                + "\nLL TX / RX 长度：系统 GATT 回调未提供"
                + "\n" + infoStatus;
    }

    private String connectionParametersDetails() {
        String result = "连接参数：" + CsvLabels.value("connection_parameters_status", connectionParameters.status());
        if (!connectionParameters.hasValue()) return result;
        if (!connectionParameters.status().equals("confirmed_callback")) result += "（保留最近确认值）";
        return result + "\n连接间隔：" + connectionParameters.intervalMs() + " ms"
                + " · 外设延迟：" + connectionParameters.latencyEvents() + " 个事件"
                + "\n监督超时：" + connectionParameters.supervisionTimeoutMs() + " ms";
    }

    private ConnectionMetadata connectionMetadata(long now) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("scope", "this_app_gatt_connection");
        values.put("device_name", simpleName); values.put("device_address", address);
        values.put("device_type", deviceType); values.put("transport", "LE"); values.put("bond_state", bondState);
        values.put("gatt_connected", Boolean.toString(connected)); values.put("connected_elapsed_realtime_ns", stamp(connectedNs));
        values.put("att_mtu_bytes", mtu == 0 ? "" : Integer.toString(mtu));
        values.put("att_mtu_status", mtuStatus); values.put("att_mtu_source", "onMtuChanged");
        values.put("att_mtu_observed_ns", stamp(mtuNs));
        values.put("att_notification_pdu_value_space_bytes", mtu == 0 ? "" : Integer.toString(mtu - 3));
        values.put("phy_tx", txPhy == 0 ? "" : phy(txPhy)); values.put("phy_rx", rxPhy == 0 ? "" : phy(rxPhy));
        values.put("phy_status", phyStatus); values.put("phy_source", phySource); values.put("phy_observed_ns", stamp(phyNs));
        values.put("rssi_dbm", rssi == null ? "" : rssi.toString()); values.put("rssi_status", rssiStatus);
        values.put("rssi_source", "onReadRemoteRssi"); values.put("rssi_observed_ns", stamp(rssiNs));
        values.put("ll_tx_max_octets", ""); values.put("ll_rx_max_octets", "");
        values.put("ll_length_status", "unavailable_gatt_callback");
        connectionParameters.writeTo(values);
        values.put("encryption_status", "unknown_bond_state_is_not_encryption_state");
        values.put("service_uuid", selected == null ? "" : selected.characteristic.getService().getUuid().toString());
        values.put("service_instance", selected == null ? "" : Integer.toString(selected.characteristic.getService().getInstanceId()));
        values.put("characteristic_uuid", selected == null ? "" : selected.characteristic.getUuid().toString());
        values.put("characteristic_instance", selected == null ? "" : Integer.toString(selected.characteristic.getInstanceId()));
        values.put("characteristic_properties", selected == null ? "" : propertiesText(selected.characteristic.getProperties()));
        values.put("subscription", selected == null ? "" : selected.mode);
        return new ConnectionMetadata(now, values);
    }

    private static String stamp(long ns) { return ns < 0 ? "" : Long.toString(ns); }

    private static String keyOf(BluetoothGattCharacteristic characteristic) {
        BluetoothGattService service = characteristic.getService();
        if (service == null) return "";
        return service.getUuid() + "/" + service.getInstanceId() + "/"
                + characteristic.getUuid() + "/" + characteristic.getInstanceId();
    }

    private static String propertiesText(int properties) {
        StringBuilder text = new StringBuilder();
        if ((properties & BluetoothGattCharacteristic.PROPERTY_READ) != 0) text.append("Read ");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) text.append("Write ");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) text.append("WriteNoResponse ");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) text.append("Notify ");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) text.append("Indicate ");
        return text.length() == 0 ? "无常见读写/通知属性" : text.toString().trim();
    }

    private static Channel uniqueMatch(List<Channel> candidates, String identity) {
        Channel match = null;
        for (Channel candidate : candidates) {
            if (!candidate.identity.equals(identity)) continue;
            if (match != null) return null;
            match = candidate;
        }
        return match;
    }

    static final class Channel {
        final String key, label, mode, identity;
        final boolean indicate;
        private final BluetoothGattCharacteristic characteristic;
        Channel(BluetoothGattCharacteristic characteristic, boolean indicate) {
            this.characteristic = characteristic;
            this.indicate = indicate;
            this.key = keyOf(characteristic);
            this.mode = indicate ? "Indicate" : "Notify";
            this.identity = characteristic.getService().getUuid() + "/" + characteristic.getUuid() + "/" + mode;
            this.label = mode + "\n服务 " + characteristic.getService().getUuid() + " #" + characteristic.getService().getInstanceId()
                    + "\n特征 " + characteristic.getUuid() + " #" + characteristic.getInstanceId();
        }
    }

    static final class State {
        final String deviceName, status, services, connectionDetails, address;
        final boolean connected, busy, ready, reconnecting;
        final Channel selected;
        final List<Channel> channels;
        State(String deviceName, String status, String services, String connectionDetails, String address, boolean connected, boolean busy, boolean ready, boolean reconnecting,
              Channel selected, List<Channel> channels) {
            this.deviceName = deviceName; this.status = status; this.services = services;
            this.connectionDetails = connectionDetails; this.address = address;
            this.connected = connected; this.busy = busy; this.ready = ready; this.selected = selected; this.channels = channels;
            this.reconnecting = reconnecting;
        }
        String uniqueSelectedIdentity() {
            return ready && selected != null && uniqueMatch(channels, selected.identity) != null ? selected.identity : "";
        }
    }
}
