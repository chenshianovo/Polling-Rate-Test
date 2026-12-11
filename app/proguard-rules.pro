# SDK 35 does not know this callback; the system may dispatch it by its original signature.
# Do not shrink, rename or optimize away the compatibility entry point.
-keepclassmembers class com.gamepad.rate.BleGattClient$* {
    public void onConnectionUpdated(android.bluetooth.BluetoothGatt, int, int, int, int);
}
