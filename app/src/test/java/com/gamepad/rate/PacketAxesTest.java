package com.gamepad.rate;

import org.junit.Test;
import java.util.Arrays;
import static org.junit.Assert.*;

public class PacketAxesTest {
    private static final byte[] MB05_RELEASE = {
            (byte) 0xa5, 1, 0x7b, (byte) 0x89, 4,
            (byte) 0xa5, 1, 0x7e, (byte) 0x84, 2,
            (byte) 0xa5, 1, 0x7f, 0x7f, (byte) 0xfe};

    @Test public void mb05ManualOffsetsWarnOnHeaderAndShowLastVerifiedPoint() {
        PacketAxes axes = new PacketAxes();
        axes.configure(PacketAxes.Format.U8, 0, 1, false, false, 65535);
        axes.packet(1, MB05_RELEASE, false);
        assertTrue(axes.calibrationProblem().contains("A5 01"));
        assertThrows(IllegalArgumentException.class, axes::startCalibration);
        assertFalse(axes.calibrating);
        axes.configure(PacketAxes.Format.U8, 2, 3, false, false, 65535);
        axes.packet(2, MB05_RELEASE, false);
        assertNull(axes.calibrationProblem());
        assertEquals(127, axes.rawX);
        assertEquals(127, axes.rawY);
        axes.packet(3, new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, false);
        assertEquals(3, axes.rawX);
        assertEquals(4, axes.rawY);
    }

    @Test public void calibrationCanStartAtEdgeAndRequiresBothAxesAndRelease() {
        PacketAxes axes = new PacketAxes();
        axes.packet(1, packed(342, 2526), false);
        axes.startCalibration();
        axes.packet(2, packed(2761, 2526), false);
        assertTrue(axes.calibrationProblem().contains("Y 轴"));
        axes.packet(3, packed(1446, 1274), false);
        axes.packet(4, packed(1446, 3853), false);
        assertThrows(IllegalArgumentException.class, axes::finishCalibration);
        assertTrue(axes.calibrating);
        axes.packet(5, packed(1446, 2526), false);
        axes.finishCalibration();
        assertEquals(1446, axes.range(true).center);
        assertEquals(2526, axes.range(false).center);
    }

    @Test public void mb05AutoLeftReassemblesEverySplitAndRequiresTheChecksumByte() {
        for (int cut = 1; cut < MB05_RELEASE.length; cut++) {
            PacketAxes axes = new PacketAxes();
            axes.packet(1, Arrays.copyOf(MB05_RELEASE, cut), false);
            assertEquals(cut >= 5, axes.hasPoint);
            if (axes.hasPoint) {
                assertEquals(cut < 10 ? 123 : 126, axes.rawX);
                assertEquals(cut < 10 ? 137 : 132, axes.rawY);
            }
            int end = (cut / 5 + 1) * 5;
            axes.packet(2, Arrays.copyOfRange(MB05_RELEASE, cut, end), false);
            assertEquals(PacketAxes.Format.U8, axes.valueType);
            assertEquals(MB05_RELEASE[end - 3] & 255, axes.rawX);
            assertEquals(MB05_RELEASE[end - 2] & 255, axes.rawY);
        }
    }

    @Test public void mb05CalibrationIncludesEveryPointInOneDelivery() {
        PacketAxes axes = new PacketAxes();
        axes.startCalibration();
        axes.packet(1, new byte[]{
                (byte) 0xa5, 1, 10, 127, (byte) 137,
                (byte) 0xa5, 1, (byte) 240, 127, 111,
                (byte) 0xa5, 1, 127, 20, (byte) 147,
                (byte) 0xa5, 1, 127, (byte) 230, 101,
                (byte) 0xa5, 1, 127, 127, (byte) 254}, false);
        axes.finishCalibration();
        assertEquals(10, axes.range(true).min);
        assertEquals(240, axes.range(true).max);
        assertEquals(20, axes.range(false).min);
        assertEquals(230, axes.range(false).max);
        assertEquals(0f, axes.x, 0f);
        assertEquals(0f, axes.y, 0f);
    }

    @Test public void mb05RejectsBadChecksumAndNeverSuppliesTheRightStick() {
        PacketAxes axes = new PacketAxes();
        axes.packet(1, new byte[]{(byte) 0xa5, 1, 127, 127, (byte) 255}, false);
        assertFalse(axes.hasPoint);
        axes.configure(PacketAxes.Format.AUTO_RIGHT, 0, 1, false, false, 5);
        axes.packet(2, MB05_RELEASE, false);
        assertFalse(axes.hasPoint);
    }

    @Test public void mb05MergedReleaseCountsReportsButTimesDeliveries() {
        PacketRateSession session = new PacketRateSession();
        session.configureReports(ReportFormat.fixed(5, "A5 01"), session.generation());
        session.start(0, 0, "BLE", "Notify", "test");
        session.accept(1_000_000, Arrays.copyOf(MB05_RELEASE, 5));
        assertEquals(-1, session.axes.intervalNs);
        session.accept(8_500_000, MB05_RELEASE);
        assertEquals(127, session.axes.rawX);
        assertEquals(127, session.axes.rawY);
        assertEquals(7_500_000, session.axes.intervalNs);
        assertEquals(2, session.view(9_000_000).count);
        assertEquals(4, session.view(9_000_000).reports);
    }

    @Test public void autoDetectsFff1MovementWithCountingOffAndIgnoresOtherMessages() {
        PacketRateSession session = new PacketRateSession();
        session.start(0, 0, "BLE", "FFF1", "test");
        PacketAxes axes = session.axes;
        session.accept(1, new byte[]{0x38, 0x38, 0x3a, 0x32, 0x61, 0x22, 0x7d, 0});
        session.accept(2, new byte[]{0x33, 0x14, 1, 2, 3, 4});
        assertFalse(axes.hasPoint);
        session.accept(3, new byte[]{0x14, 1, (byte) 0xa0, (byte) 0x95, (byte) 0xe8,
                0x14, 1, (byte) 0xb6, (byte) 0xa5, 2});
        assertEquals(0x5b6, axes.rawX);
        assertEquals(0xa02, axes.rawY);
        session.accept(4, new byte[]{0x14});
        session.accept(5, new byte[]{1, (byte) 0xc5});
        assertEquals(0x5b6, axes.rawX);
        session.accept(6, new byte[]{(byte) 0x95, (byte) 0xfa});
        assertEquals(0x5c5, axes.rawX);
        assertEquals(0x9fa, axes.rawY);
        assertFalse(session.reportFormat().enabled());
        assertEquals(6, session.view(7).count);
        assertEquals(0, session.view(7).reports);
    }

    @Test public void calibrationBeforeFirstReportUsesFinalNeutralAndMeasuredTravel() {
        PacketAxes axes = new PacketAxes();
        axes.startCalibration();
        assertThrows(IllegalArgumentException.class, axes::finishCalibration);
        assertTrue(axes.calibrating);
        axes.packet(1, packed(342, 2526), false);
        axes.packet(2, packed(2761, 2526), false);
        axes.packet(3, packed(1446, 1274), false);
        axes.packet(4, packed(1446, 3853), false);
        axes.packet(5, packed(1446, 2526), false);
        axes.finishCalibration();
        assertEquals(0f, axes.x, 0f);
        assertEquals(0f, axes.y, 0f);
        axes.packet(6, packed(342, 3853), false);
        assertEquals(-1f, axes.x, 0f);
        assertEquals(1f, axes.y, 0f);
        axes.packet(7, packed(2761, 1274), false);
        assertEquals(1f, axes.x, 0f);
        assertEquals(-1f, axes.y, 0f);
    }

    @Test public void autoDetectionKeepsPartialS05FramesEvenWhenBodyLooksLikePackedAxes() {
        PacketAxes axes = new PacketAxes();
        byte[] input = {(byte) 0xa5, 0x12, 7, 0x14, 1, 2, 3, 4, 0, 0, 0, 0, 0, 81, 82, 83, 84, 0};
        for (int i = 3; i < input.length - 1; i++) input[input.length - 1] += input[i];
        axes.packet(1, java.util.Arrays.copyOfRange(input, 0, 3), false);
        axes.packet(2, java.util.Arrays.copyOfRange(input, 3, 8), false);
        assertFalse(axes.hasPoint);
        axes.packet(3, java.util.Arrays.copyOfRange(input, 8, input.length), false);
        assertEquals(81, axes.rawX);
        assertEquals(83, axes.rawY);
    }

    private static byte[] packed(int x, int y) {
        return new byte[]{0x14, 1, (byte) x, (byte) ((x >> 8) | ((y >> 8) << 4)), (byte) y};
    }

    @Test public void sampleFormatRendersLastCompleteReportButTimesDeliveriesOnly() {
        PacketRateSession session = new PacketRateSession();
        session.configureReports(ReportFormat.fixed(5, "14 01"), session.generation());
        session.start(0, 0, "BLE", "Notify", "test");
        byte[] merged = {0x14, 1, (byte) 0xaa, 0x43, (byte) 0xf9, 0x14, 1, 0x3d, 0x53, 0x51};
        session.accept(2_000_000, merged);
        PacketAxes axes = session.axes;
        assertEquals(-1, axes.intervalNs);
        assertEquals(829, axes.rawX);
        assertEquals(1361, axes.rawY);
        session.accept(10_125_000, new byte[]{0x14, 1});
        assertEquals(8_125_000, axes.intervalNs);
        assertEquals(829, axes.rawX);
        session.accept(11_000_000, new byte[]{(byte) 0xe0, 0x52, (byte) 0xb3});
        assertEquals(875_000, axes.intervalNs);
        assertEquals(736, axes.rawX);
        assertEquals(1459, axes.rawY);
        session.pause(12_000_000);
        assertEquals(3, session.export().reports);
        assertArrayEquals(merged, session.export().payloads[0]);
    }

    @Test public void calibrationUsesAllReportsAndSurvivesReconnectionButNotChannelChange() {
        PacketRateSession session = new PacketRateSession();
        session.configureReports(ReportFormat.fixed(2, ""), session.generation());
        PacketAxes axes = session.axes;
        axes.configure(PacketAxes.Format.U8, 0, 1, false, true, 2);
        session.start(0, 0, "USB", "IN", "test");
        session.accept(0, new byte[]{100, 110});
        axes.startCalibration();
        session.accept(10, new byte[]{10, 110, (byte) 220, 110, 100, 20, 100, (byte) 230, 100, 110});
        axes.finishCalibration();
        assertEquals(0, axes.x, 0);
        assertEquals(0, axes.y, 0);
        session.accept(20, new byte[]{55, (byte) 170});
        assertEquals(-0.5, axes.x, 0.0001);
        assertEquals(-0.5, axes.y, 0.0001);
        session.pause(30);
        assertTrue(session.resume(10_000_030));
        assertFalse(axes.hasPoint);
        session.accept(10_000_040, new byte[]{(byte) 220, 20});
        assertEquals(-1, axes.intervalNs);
        assertEquals(1, axes.x, 0);
        assertEquals(1, axes.y, 0);
        session.channelChanged();
        assertFalse(axes.hasPoint);
        assertNull(axes.range(true));
        assertEquals(PacketAxes.Format.AUTO_LEFT, axes.format);
    }

    @Test public void rawMappingHonorsOffsetsByteOrderAndSignAndSkipsShortReports() {
        PacketAxes axes = new PacketAxes();
        byte[] report = {7, 1, (byte) 0xff, (byte) 0x80, 0};
        axes.configure(PacketAxes.Format.S16_LE, 1, 3, false, false, 5);
        axes.report(new byte[]{7, 1});
        assertFalse(axes.hasPoint);
        axes.report(report);
        assertEquals(-255, axes.rawX);
        assertEquals(128, axes.rawY);
        axes.configure(PacketAxes.Format.U16_BE, 1, 3, false, false, 5);
        axes.report(report);
        assertEquals(511, axes.rawX);
        assertEquals(32768, axes.rawY);
        assertThrows(IllegalArgumentException.class,
                () -> axes.configure(PacketAxes.Format.U16_BE, 1, 2, false, false, 5));
        assertThrows(IllegalArgumentException.class,
                () -> axes.configure(PacketAxes.Format.U16_BE, 1, 4, false, false, 5));
    }

    @Test public void failedCalibrationKeepsManualRangeAndNewSegmentDropsPartialTrialReport() {
        PacketRateSession session = new PacketRateSession();
        PacketAxes axes = session.axes;
        axes.configure(PacketAxes.Format.PACKED_12, 0, 1, false, false, 65535);
        session.start(0, 0, "BLE", "Notify", "test");
        axes.setRanges(new PacketAxes.Range(200, 1000, 3000), new PacketAxes.Range(200, 1200, 3800));
        session.accept(0, new byte[]{0x14, 1, (byte) 0xe8, 0x43, (byte) 0xb0});
        axes.startCalibration();
        session.accept(5, new byte[]{0x14, 1, (byte) 0xe8, 0x43, (byte) 0xb0, 0x14, 1});
        assertThrows(IllegalArgumentException.class, axes::finishCalibration);
        assertEquals(1000, axes.range(true).center);
        session.pause(10);
        assertFalse(axes.calibrating);
        session.resume(20);
        session.accept(25, new byte[]{1, 2, 3});
        assertFalse(axes.hasPoint);
        session.accept(30, new byte[]{0x14, 1, (byte) 0xe8, 0x43, (byte) 0xb0});
        assertEquals(0, axes.x, 0);
        assertEquals(0, axes.y, 0);
        assertEquals(5, axes.intervalNs);
    }
}
