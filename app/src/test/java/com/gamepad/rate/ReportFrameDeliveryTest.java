package com.gamepad.rate;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReportFrameDeliveryTest {
    @Test public void deliversEachCompleteReportSynchronouslyInOneReusedBuffer() {
        List<byte[]> frames = new ArrayList<>();
        List<byte[]> buffers = new ArrayList<>();
        ReportStreamDecoder decoder = new ReportStreamDecoder(ReportFormat.fixed(5, "14 01"), frame -> {
            buffers.add(frame);
            frames.add(frame.clone());
        });
        decoder.accept(new byte[]{0x14, 1, (byte) 0xaa});
        assertTrue(frames.isEmpty());
        ReportStreamDecoder.Result result = decoder.accept(new byte[]{
                0x43, (byte) 0xf9, 0x14, 1, 0x3d, 0x53, 0x51, 0x14});
        assertEquals(2, result.reports);
        assertEquals(1, result.splitReports);
        assertEquals(1, result.pendingBytes);
        assertEquals(2, frames.size());
        assertSame(buffers.get(0), buffers.get(1));
        assertArrayEquals(new byte[]{0x14, 1, (byte) 0xaa, 0x43, (byte) 0xf9}, frames.get(0));
        assertArrayEquals(new byte[]{0x14, 1, 0x3d, 0x53, 0x51}, frames.get(1));
    }

    @Test public void overlappingHeaderResynchronizesAndDiscardDropsThePartialBody() {
        List<byte[]> frames = new ArrayList<>();
        ReportStreamDecoder decoder = new ReportStreamDecoder(ReportFormat.fixed(5, "11 11 22"),
                frame -> frames.add(frame.clone()));
        decoder.accept(new byte[]{0x11, 0x11, 0x22, 0x44});
        assertEquals(4, decoder.discardPending());
        assertEquals(1, decoder.accept(new byte[]{0x55, 0x11, 0x11}).skippedBytes);
        assertTrue(frames.isEmpty());
        ReportStreamDecoder.Result result = decoder.accept(new byte[]{0x11, 0x22, 3, 4});
        assertEquals(1, result.skippedBytes);
        assertEquals(1, result.splitReports);
        assertEquals(1, frames.size());
        assertArrayEquals(new byte[]{0x11, 0x11, 0x22, 3, 4}, frames.get(0));
    }

    @Test public void headerlessBlocksUseAllBytesAndDiscardRestartsAlignment() {
        List<byte[]> frames = new ArrayList<>();
        ReportStreamDecoder decoder = new ReportStreamDecoder(ReportFormat.fixed(2, ""),
                frame -> frames.add(frame.clone()));
        decoder.accept(new byte[]{1});
        decoder.accept(new byte[]{2, 3, 4, 5});
        assertEquals(1, decoder.discardPending());
        decoder.accept(new byte[]{6, 7});
        assertEquals(3, frames.size());
        assertArrayEquals(new byte[]{1, 2}, frames.get(0));
        assertArrayEquals(new byte[]{3, 4}, frames.get(1));
        assertArrayEquals(new byte[]{6, 7}, frames.get(2));
    }

    @Test public void fullLengthPrefixIsItselfACompleteReport() {
        List<byte[]> frames = new ArrayList<>();
        ReportStreamDecoder decoder = new ReportStreamDecoder(ReportFormat.fixed(2, "14 01"),
                frame -> frames.add(frame.clone()));
        decoder.accept(new byte[]{0x14});
        decoder.accept(new byte[0]);
        assertTrue(frames.isEmpty());
        decoder.accept(new byte[]{1, 2, 0x14, 1});
        assertEquals(2, frames.size());
        for (byte[] frame : frames) assertArrayEquals(new byte[]{0x14, 1}, frame);
    }
}
