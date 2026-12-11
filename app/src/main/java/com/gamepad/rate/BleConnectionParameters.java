package com.gamepad.rate;

import java.util.Locale;
import java.util.Map;

/** Worker-confined observations; a failed callback never replaces the last confirmed values. */
final class BleConnectionParameters {
    private boolean confirmed;
    private int interval, latency, timeout;
    private long confirmedNs = -1, callbackNs = -1;
    private String state = "not_reported", callbackStatus = "";

    void reset() {
        confirmed = false;
        interval = latency = timeout = 0;
        confirmedNs = callbackNs = -1;
        state = "not_reported";
        callbackStatus = "";
    }

    void onCallback(int interval, int latency, int timeout, int status, long observedNs) {
        callbackStatus = Integer.toString(status);
        callbackNs = observedNs;
        if (status != 0) {
            state = "callback_failed_" + status;
            return;
        }
        // Android reports interval in 1.25 ms units and supervision timeout in 10 ms units.
        if (interval < 6 || interval > 3200 || latency < 0 || latency > 499
                || timeout < 10 || timeout > 3200) {
            state = "invalid_callback_value";
            return;
        }
        this.interval = interval;
        this.latency = latency;
        this.timeout = timeout;
        confirmedNs = observedNs;
        confirmed = true;
        state = "confirmed_callback";
    }

    boolean hasValue() { return confirmed; }

    String intervalMs() { return confirmed ? String.format(Locale.US, "%.2f", interval * 1.25) : ""; }

    String latencyEvents() { return confirmed ? Integer.toString(latency) : ""; }

    String supervisionTimeoutMs() { return confirmed ? Integer.toString(timeout * 10) : ""; }

    String status() { return state; }

    void writeTo(Map<String, String> values) {
        values.put("connection_interval_ms", intervalMs());
        values.put("peripheral_latency_events", latencyEvents());
        values.put("supervision_timeout_ms", supervisionTimeoutMs());
        values.put("connection_parameters_status", state);
        values.put("connection_parameters_source", confirmed ? "onConnectionUpdated" : "");
        values.put("connection_parameters_observed_ns", stamp(confirmedNs));
        values.put("connection_parameters_callback_status", callbackStatus);
        values.put("connection_parameters_callback_observed_ns", stamp(callbackNs));
    }

    private static String stamp(long ns) { return ns < 0 ? "" : Long.toString(ns); }
}
