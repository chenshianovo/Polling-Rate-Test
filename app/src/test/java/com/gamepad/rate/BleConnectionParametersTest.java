package com.gamepad.rate;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class BleConnectionParametersTest {
    @Test public void noCallbackLeavesValuesAndProvenanceUnknown() {
        BleConnectionParameters parameters = new BleConnectionParameters();
        assertFalse(parameters.hasValue());
        assertEquals("not_reported", parameters.status());
        Map<String, String> values = snapshot(parameters);
        assertEquals(8, values.size());
        assertEquals("", values.get("connection_interval_ms"));
        assertEquals("", values.get("peripheral_latency_events"));
        assertEquals("", values.get("supervision_timeout_ms"));
        assertEquals("", values.get("connection_parameters_source"));
        assertEquals("", values.get("connection_parameters_observed_ns"));
        assertEquals("", values.get("connection_parameters_callback_status"));
        assertEquals("", values.get("connection_parameters_callback_observed_ns"));
    }

    @Test public void confirmedValuesUseMillisecondsAndDecimalPointInEveryLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.GERMANY);
            BleConnectionParameters parameters = new BleConnectionParameters();
            parameters.onCallback(7, 3, 200, 0, 123456789L);
            assertTrue(parameters.hasValue());
            assertEquals("8.75", parameters.intervalMs());
            assertEquals("3", parameters.latencyEvents());
            assertEquals("2000", parameters.supervisionTimeoutMs());
            Map<String, String> values = snapshot(parameters);
            assertEquals("confirmed_callback", values.get("connection_parameters_status"));
            assertEquals("onConnectionUpdated", values.get("connection_parameters_source"));
            assertEquals("123456789", values.get("connection_parameters_observed_ns"));
            assertEquals("0", values.get("connection_parameters_callback_status"));
            assertEquals("123456789", values.get("connection_parameters_callback_observed_ns"));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test public void documentedNumericBoundsAreAccepted() {
        BleConnectionParameters parameters = new BleConnectionParameters();
        parameters.onCallback(6, 0, 10, 0, 0);
        assertEquals("7.50", parameters.intervalMs());
        assertEquals("0", parameters.latencyEvents());
        assertEquals("100", parameters.supervisionTimeoutMs());
        assertEquals("0", snapshot(parameters).get("connection_parameters_observed_ns"));
        parameters.onCallback(3200, 0, 3200, 0, 1);
        assertEquals("4000.00", parameters.intervalMs());
        assertEquals("32000", parameters.supervisionTimeoutMs());
        parameters.onCallback(6, 499, 3200, 0, 2);
        assertEquals("499", parameters.latencyEvents());
        assertEquals("confirmed_callback", parameters.status());
    }

    @Test public void invalidSuccessfulCallbacksNeverInventValues() {
        int[][] invalid = {
                {5, 0, 100}, {3201, 0, 100}, {6, -1, 100}, {6, 500, 100},
                {6, 0, 9}, {6, 0, 3201}, {Integer.MIN_VALUE, 0, 100},
                {6, 0, Integer.MAX_VALUE}
        };
        for (int[] input : invalid) {
            BleConnectionParameters parameters = new BleConnectionParameters();
            parameters.onCallback(input[0], input[1], input[2], 0, 30);
            assertFalse(parameters.hasValue());
            assertEquals("invalid_callback_value", parameters.status());
            Map<String, String> values = snapshot(parameters);
            assertEquals("", values.get("connection_interval_ms"));
            assertEquals("", values.get("connection_parameters_source"));
            assertEquals("", values.get("connection_parameters_observed_ns"));
            assertEquals("0", values.get("connection_parameters_callback_status"));
            assertEquals("30", values.get("connection_parameters_callback_observed_ns"));
        }
    }

    @Test public void failureWithoutPriorSuccessKeepsUnknownValuesAndRecordsError() {
        BleConnectionParameters parameters = new BleConnectionParameters();
        parameters.onCallback(6, 0, 100, 133, 10);
        assertFalse(parameters.hasValue());
        assertEquals("callback_failed_133", parameters.status());
        Map<String, String> values = snapshot(parameters);
        assertEquals("", values.get("connection_interval_ms"));
        assertEquals("", values.get("connection_parameters_source"));
        assertEquals("", values.get("connection_parameters_observed_ns"));
        assertEquals("133", values.get("connection_parameters_callback_status"));
        assertEquals("10", values.get("connection_parameters_callback_observed_ns"));
    }

    @Test public void failedAndInvalidUpdatesPreserveLastConfirmedValuesAndTheirTime() {
        BleConnectionParameters parameters = new BleConnectionParameters();
        parameters.onCallback(24, 2, 200, 0, 10);
        parameters.onCallback(40, 0, 300, 133, 20);
        assertTrue(parameters.hasValue());
        assertEquals("30.00", parameters.intervalMs());
        assertEquals("2", parameters.latencyEvents());
        assertEquals("2000", parameters.supervisionTimeoutMs());
        Map<String, String> failure = snapshot(parameters);
        assertEquals("callback_failed_133", failure.get("connection_parameters_status"));
        assertEquals("10", failure.get("connection_parameters_observed_ns"));
        assertEquals("20", failure.get("connection_parameters_callback_observed_ns"));
        parameters.onCallback(0, 0, 0, 0, 30);
        Map<String, String> invalid = snapshot(parameters);
        assertEquals("invalid_callback_value", invalid.get("connection_parameters_status"));
        assertEquals("30.00", invalid.get("connection_interval_ms"));
        assertEquals("onConnectionUpdated", invalid.get("connection_parameters_source"));
        assertEquals("10", invalid.get("connection_parameters_observed_ns"));
        assertEquals("0", invalid.get("connection_parameters_callback_status"));
        assertEquals("30", invalid.get("connection_parameters_callback_observed_ns"));
    }

    @Test public void resetClearsValuesAndBothCallbackTimes() {
        BleConnectionParameters parameters = new BleConnectionParameters();
        parameters.onCallback(24, 2, 200, 0, 10);
        parameters.onCallback(0, 0, 0, -1, 20);
        parameters.reset();
        assertFalse(parameters.hasValue());
        assertEquals(snapshot(new BleConnectionParameters()), snapshot(parameters));
        parameters.onCallback(6, 0, 100, 0, 30);
        assertEquals("7.50", parameters.intervalMs());
        assertEquals("30", snapshot(parameters).get("connection_parameters_observed_ns"));
    }

    @Test public void exportedValuesStayFrozenAfterNewCallbacksAndReset() {
        BleConnectionParameters parameters = new BleConnectionParameters();
        parameters.onCallback(6, 0, 100, 0, 10);
        Map<String, String> frozen = snapshot(parameters);
        Map<String, String> expected = new LinkedHashMap<>(frozen);
        parameters.onCallback(24, 2, 200, 0, 20);
        assertEquals("30.00", snapshot(parameters).get("connection_interval_ms"));
        assertEquals(expected, frozen);
        parameters.reset();
        assertEquals(expected, frozen);
    }

    private static Map<String, String> snapshot(BleConnectionParameters parameters) {
        Map<String, String> values = new LinkedHashMap<>();
        parameters.writeTo(values);
        return values;
    }
}
