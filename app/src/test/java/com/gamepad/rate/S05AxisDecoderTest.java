package com.gamepad.rate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class S05AxisDecoderTest {
    // S05_B_cmp.c fixtures. input orders the axes LX, RX, LY, RY and has an inner checksum.
    private static final byte[] INPUT = hex("A5 3A CC 83 A1 63 A5 69 6E 70 75 74 A1 65 CC 00 A1 64 DC 00 12"
            + " CC A5 CC 12 CC 07 CC 01 CC 06 CC 00 CC 00 CC 00 CC 00 CC 00 CC 00"
            + " CC 2A CC 7F CC 01 CC FE CC 80 CC FF CC 2E 3E");
    // testKey with eight keys exceeds the firmware's 61-byte MTU.
    private static final byte[] FIRST = hex("A4 3D 82 CC 82 A1 63 A7 74 65 73 74 4B 65 79 A1 64 84 A3 6B 65 79"
            + " 98 CC 01 CC 02 CC 03 CC 04 CC 05 CC 06 CC 07 CC 20"
            + " A2 6C 72 92 D1 80 00 D1 7F FF A2 72 72 92 D1 FB 2E D1 12 34 A4 6D");
    private static final byte[] LAST = hex("A4 0E 01 CC 74 72 69 67 92 CC 21 CC FF 7F");
    private static final int[] INPUT_AXES = {0, 1, 128, 254, 255};
    private static final int[] TEST_AXES = {1, -32768, 32767, -1234, 4660};

    private final List<int[]> samples = new ArrayList<>();
    private final S05AxisDecoder decoder = new S05AxisDecoder((message, lx, ly, rx, ry) ->
            samples.add(new int[]{message == S05AxisDecoder.Message.TEST_KEY ? 1 : 0, lx, ly, rx, ry}));

    @Test public void mergedShortAndLongFramesWorkAcrossEveryDeliveryBoundary() {
        byte[] stream = join(INPUT, FIRST, LAST);
        for (int cut = 0; cut <= stream.length; cut++) {
            samples.clear();
            decoder.reset();
            decoder.accept(Arrays.copyOf(stream, cut));
            decoder.accept(Arrays.copyOfRange(stream, cut, stream.length));
            assertEquals("cut " + cut, 2, samples.size());
            assertArrayEquals(INPUT_AXES, samples.get(0));
            assertArrayEquals(TEST_AXES, samples.get(1));
        }
    }

    @Test public void bareMessagesAndInnerReportWorkByteByByte() {
        byte[] rawInput = hex("A5 12 07 01 06 00 00 00 00 00 00 2A 7F 01 FE 80 FF 2E");
        byte[] map = Arrays.copyOfRange(INPUT, 3, INPUT.length - 1);
        byte[] noKeys = hex("82 A1 63 A7 74 65 73 74 4B 65 79 A1 64 84 A3 6B 65 79 90"
                + " A2 6C 72 92 D1 80 00 D1 7F FF A2 72 72 92 D1 FB 2E D1 12 34 A4 74 72 69 67 92 CC 21 CC FF");
        for (byte value : join(rawInput, map, noKeys)) decoder.accept(new byte[]{value});
        assertEquals(3, samples.size());
        assertArrayEquals(INPUT_AXES, samples.get(0));
        assertArrayEquals(INPUT_AXES, samples.get(1));
        assertArrayEquals(TEST_AXES, samples.get(2));
    }

    @Test public void badChecksumCommandOrMessageStructureNeverFallsBackToEmbeddedData() {
        byte[] badOuterSum = INPUT.clone();
        badOuterSum[INPUT.length - 1]++;
        decoder.accept(badOuterSum);
        decoder.accept(changed(INPUT, 2, 0x99)); // Another command carrying an entire input map.
        decoder.accept(changed(INPUT, 15, 1));   // Nonzero error code.
        decoder.accept(changed(INPUT, 20, 17));  // Invalid MessagePack array length.
        decoder.accept(changed(INPUT, 56, 0));   // Invalid inner checksum, correct outer checksum.
        decoder.accept(changed(FIRST, 22, 0x99)); // Firmware allows at most eight keys.
        decoder.accept(LAST);
        decoder.accept(changed(FIRST, 43, 0xcd)); // Unsigned instead of signed axis.
        decoder.accept(LAST);
        decoder.accept(changed(FIRST, 50, 'l')); // Second pair is no longer rr.
        decoder.accept(LAST);
        decoder.accept(FIRST);
        decoder.accept(changed(LAST, 9, 0xc0)); // Malformed trigger.
        assertTrue(samples.isEmpty());
        decoder.accept(INPUT);
        assertEquals(1, samples.size());
    }

    @Test public void missingCorruptOrInterruptedFragmentsAreDiscardedAndPaddingIsIgnored() {
        decoder.accept(LAST);
        decoder.accept(FIRST);
        decoder.reset();
        decoder.accept(LAST);
        decoder.accept(changed(FIRST, 2, 0x83));
        decoder.accept(LAST);
        byte[] bad = LAST.clone();
        bad[LAST.length - 1] ^= 1;
        decoder.accept(FIRST);
        decoder.accept(bad);
        decoder.accept(LAST);
        assertTrue(samples.isEmpty());
        decoder.accept(Arrays.copyOf(FIRST, 64));
        decoder.accept(Arrays.copyOf(LAST, 64));
        assertEquals(1, samples.size());
        assertArrayEquals(TEST_AXES, samples.get(0));
    }

    @Test public void malformedLengthAndOversizedFragmentsDoNotPoisonTheNextMessage() {
        decoder.accept(hex("A4 00"));
        decoder.accept(hex("A5 02"));
        byte[] oversized = Arrays.copyOf(FIRST, 255);
        decoder.accept(changed(oversized, 1, 255));
        decoder.accept(LAST);
        decoder.accept(INPUT);
        assertEquals(1, samples.size());
        assertArrayEquals(INPUT_AXES, samples.get(0));
    }

    private static byte[] changed(byte[] original, int index, int value) {
        byte[] copy = original.clone();
        copy[index] = (byte) value;
        byte sum = 0;
        for (int i = 0; i < copy.length - 1; i++) sum += copy[i];
        copy[copy.length - 1] = sum;
        return copy;
    }

    private static byte[] join(byte[]... packets) {
        int length = 0;
        for (byte[] packet : packets) length += packet.length;
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] packet : packets) {
            System.arraycopy(packet, 0, result, offset, packet.length);
            offset += packet.length;
        }
        return result;
    }

    private static byte[] hex(String text) {
        String[] values = text.split(" ");
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) result[i] = (byte) Integer.parseInt(values[i], 16);
        return result;
    }
}
