package com.gamepad.rate;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.SharedPreferences;

/** Last confirmed, unambiguous subscription for starting another test from the BLE page. */
final class BleLastTarget {
    final String address, identity;

    private BleLastTarget(String address, String identity) {
        this.address = address;
        this.identity = identity;
    }

    static BleLastTarget read(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("ble_last_target", Context.MODE_PRIVATE);
        String address = prefs.getString("address", "");
        String identity = prefs.getString("channel", "");
        return BluetoothAdapter.checkBluetoothAddress(address) && !identity.isEmpty()
                ? new BleLastTarget(address, identity) : null;
    }

    static void remember(Context context, BleGattClient.State state) {
        if (!state.ready || state.selected == null) return;
        SharedPreferences.Editor edit = context.getSharedPreferences("ble_last_target", Context.MODE_PRIVATE).edit();
        String identity = state.uniqueSelectedIdentity();
        if (identity.isEmpty()) edit.clear().apply();
        else edit.putString("address", state.address).putString("channel", identity).apply();
    }
}
