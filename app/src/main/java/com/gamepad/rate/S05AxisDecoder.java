package com.gamepad.rate;

/** S05_B / M20_B axis messages and MB05's five-byte left-stick reports. */
final class S05AxisDecoder {
    enum Message { INPUT, TEST_KEY, MB05_LEFT }

    interface Listener {
        void onAxes(Message message, int lx, int ly, int rx, int ry);
    }

    private static final int SHORT = 0xa5, LONG = 0xa4, MSPK_CMD = 0xcc;
    private static final int INPUT_SIZE = 18;
    static final int MB05_SIZE = 5;
    private static final int TEST_BASE_SIZE = 49, MAX_KEYS = 8;
    private static final int MAX_MESSAGE = TEST_BASE_SIZE + MAX_KEYS * 2;

    // The firmware uses explicit uint8 (CC) and big-endian int16 (D1) MessagePack markers.
    private static final byte[] INPUT_HEADER = {
            (byte) 0x83, (byte) 0xa1, 'c', (byte) 0xa5, 'i', 'n', 'p', 'u', 't',
            (byte) 0xa1, 'e', (byte) 0xcc, 0, (byte) 0xa1, 'd', (byte) 0xdc, 0, INPUT_SIZE};
    private static final byte[] TEST_HEADER = {
            (byte) 0x82, (byte) 0xa1, 'c', (byte) 0xa7, 't', 'e', 's', 't', 'K', 'e', 'y',
            (byte) 0xa1, 'd', (byte) 0x84, (byte) 0xa3, 'k', 'e', 'y'};
    private static final byte[] TRIGGERS = {(byte) 0xa4, 't', 'r', 'i', 'g', (byte) 0x92};

    private final Listener listener;
    private final byte[] packet = new byte[255]; // LiteEMF's length includes header and checksum.
    private final byte[] assembled = new byte[MAX_MESSAGE];
    private final byte[] input = new byte[INPUT_SIZE];
    private int used, expected;
    private int assembledSize, nextIndex, fragmentSize;

    S05AxisDecoder(Listener listener) {
        this.listener = listener;
    }

    boolean hasPendingFrame() { return used != 0 || nextIndex != 0; }

    void reset() {
        used = 0;
        nextIndex = 0;
        assembledSize = 0;
    }

    void accept(byte[] payload) {
        for (byte value : payload) {
            if (used == 0) {
                if (value == 0) continue; // USB endpoints can pad a completed fragment to a fixed size.
                if (value == INPUT_HEADER[0]) expected = INPUT_HEADER.length + 2 * INPUT_SIZE;
                else if (value == TEST_HEADER[0]) expected = TEST_HEADER.length + 1;
                else if ((value & 255) == SHORT || (value & 255) == LONG) expected = 2;
                else {
                    // Do not search unrelated deliveries for embedded maps.
                    reset();
                    return;
                }
            }
            packet[used++] = value;
            if (packet[0] == INPUT_HEADER[0] || packet[0] == TEST_HEADER[0]) {
                byte[] header = packet[0] == INPUT_HEADER[0] ? INPUT_HEADER : TEST_HEADER;
                if (used <= header.length && value != header[used - 1]) {
                    reset();
                    return;
                }
            }
            if (used < expected) continue;
            if (used == 2) {
                // A5 01 is a type, not a LiteEMF length. A length of 1 is never valid.
                if ((packet[0] & 255) == SHORT && packet[1] == 1) {
                    expected = MB05_SIZE;
                    continue;
                }
                expected = packet[1] & 255;
                if (expected < ((packet[0] & 255) == SHORT ? 4 : 5)) {
                    reset();
                    return;
                }
            } else if (packet[0] == TEST_HEADER[0] && used == TEST_HEADER.length + 1) {
                int keys = (value & 255) - 0x90;
                if (keys < 0 || keys > MAX_KEYS) {
                    reset();
                    return;
                }
                expected = TEST_BASE_SIZE + 2 * keys;
            } else {
                decodePacket();
                used = 0;
            }
        }
    }

    static boolean isMb05Stick(byte[] data, int offset) {
        return offset + MB05_SIZE <= data.length && (data[offset] & 255) == SHORT && data[offset + 1] == 1
                && (byte) (data[offset + 2] + data[offset + 3]) == data[offset + 4];
    }

    private void decodePacket() {
        int tag = packet[0] & 255;
        if (tag != LONG) nextIndex = 0;
        if (tag != LONG && tag != SHORT) {
            decodeMessage(packet, 0, used);
            return;
        }
        if (tag == SHORT && packet[1] == 1) {
            if (isMb05Stick(packet, 0)) {
                listener.onAxes(Message.MB05_LEFT, packet[2] & 255, packet[3] & 255, 0, 0);
            }
            return;
        }
        if (tag == SHORT && used == INPUT_SIZE && packet[2] == 7) {
            decodeInput(packet);
            return;
        }
        int commandOffset = tag == SHORT ? 2 : 3;
        if ((packet[commandOffset] & 255) != MSPK_CMD || !checksum(packet, 0, used)) {
            nextIndex = 0;
            return;
        }
        if (tag == SHORT) {
            decodeMessage(packet, 3, used - 4);
            return;
        }

        // Bit 7 starts a new message. The remaining count includes this fragment, down to 1.
        int index = packet[2] & 0x7f;
        int size = used - 5;
        if ((packet[2] & 0x80) != 0) {
            nextIndex = index;
            assembledSize = 0;
            fragmentSize = size;
        }
        if (index == 0 || index != nextIndex || size == 0 || size > fragmentSize
                || (index > 1 && size != fragmentSize) || assembledSize + size > assembled.length) {
            nextIndex = 0;
            return;
        }
        System.arraycopy(packet, 4, assembled, assembledSize, size);
        assembledSize += size;
        nextIndex--;
        if (nextIndex == 0) decodeMessage(assembled, 0, assembledSize);
    }

    private void decodeMessage(byte[] data, int offset, int length) {
        if (length == INPUT_HEADER.length + 2 * INPUT_SIZE && matches(data, offset, INPUT_HEADER)) {
            int pos = offset + INPUT_HEADER.length;
            for (int i = 0; i < INPUT_SIZE; i++) {
                if ((data[pos++] & 255) != 0xcc) return;
                input[i] = data[pos++];
            }
            decodeInput(input);
            return;
        }
        if (length < TEST_BASE_SIZE || !matches(data, offset, TEST_HEADER)) return;
        int pos = offset + TEST_HEADER.length;
        int keys = (data[pos++] & 255) - 0x90;
        if (keys < 0 || keys > MAX_KEYS || length != TEST_BASE_SIZE + 2 * keys) return;
        for (int i = 0; i < keys; i++) {
            if ((data[pos++] & 255) != 0xcc) return;
            int key = data[pos++] & 255;
            if (key < 1 || key > 32) return;
        }
        int left = pos, right = pos + 10, triggers = pos + 20;
        if (!stickPair(data, left, 'l') || !stickPair(data, right, 'r')
                || !matches(data, triggers, TRIGGERS)
                || (data[triggers + 6] & 255) != 0xcc || (data[triggers + 8] & 255) != 0xcc) return;
        listener.onAxes(Message.TEST_KEY, signed16(data, left + 5), signed16(data, left + 8),
                signed16(data, right + 5), signed16(data, right + 8));
    }

    private void decodeInput(byte[] data) {
        if ((data[0] & 255) != SHORT || data[1] != INPUT_SIZE || data[2] != 7
                || !checksum(data, 3, INPUT_SIZE)) return;
        // The input report transmits LX, RX, LY, RY, unlike testKey's two separate pairs.
        listener.onAxes(Message.INPUT, data[13] & 255, data[15] & 255, data[14] & 255, data[16] & 255);
    }

    private static boolean checksum(byte[] bytes, int start, int end) {
        int sum = 0;
        for (int i = start; i < end - 1; i++) sum += bytes[i] & 255;
        return (byte) sum == bytes[end - 1];
    }

    private static boolean matches(byte[] data, int start, byte[] expected) {
        for (int i = 0; i < expected.length; i++) {
            if (data[start + i] != expected[i]) return false;
        }
        return true;
    }

    private static boolean stickPair(byte[] data, int pos, char side) {
        return (data[pos] & 255) == 0xa2 && data[pos + 1] == side && data[pos + 2] == 'r'
                && (data[pos + 3] & 255) == 0x92 && (data[pos + 4] & 255) == 0xd1
                && (data[pos + 7] & 255) == 0xd1;
    }

    private static int signed16(byte[] data, int pos) {
        return (data[pos] << 8) | (data[pos + 1] & 255);
    }
}
