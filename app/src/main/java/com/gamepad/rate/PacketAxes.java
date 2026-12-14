package com.gamepad.rate;

/** Accessed under the owning PacketRateSession lock. One delivery may contain many coordinates. */
final class PacketAxes {
    enum Format {
        AUTO_LEFT("自动 · 左轴（含 A5 01 / 14 01）"),
        AUTO_RIGHT("自动 · 右轴（input / testKey）"),
        PACKED_12("14 01 · 双 12 位（试配）", 0, 4095, 0, false),
        U8("8 位无符号", 0, 255, 1, false),
        S8("8 位有符号", -128, 127, 1, false),
        U16_LE("16 位无符号 · 小端", 0, 65535, 2, true),
        S16_LE("16 位有符号 · 小端", -32768, 32767, 2, true),
        U16_BE("16 位无符号 · 大端", 0, 65535, 2, false),
        S16_BE("16 位有符号 · 大端", -32768, 32767, 2, false);

        final String title;
        final int min, max, width;
        final boolean littleEndian;

        Format(String title) { this(title, 0, 0, 0, false); }

        Format(String title, int min, int max, int width, boolean littleEndian) {
            this.title = title;
            this.min = min;
            this.max = max;
            this.width = width;
            this.littleEndian = littleEndian;
        }

        boolean automatic() { return this == AUTO_LEFT || this == AUTO_RIGHT; }
        int center() { return (min + max + 1) / 2; }

        int read(byte[] report, int offset) {
            if (width == 1) return min < 0 ? report[offset] : report[offset] & 255;
            int high = report[littleEndian ? offset + 1 : offset];
            int low = report[littleEndian ? offset : offset + 1] & 255;
            return ((min < 0 ? high : high & 255) << 8) | low;
        }

        @Override public String toString() { return title; }
    }

    static final class Range {
        final int min, center, max;

        Range(int min, int center, int max) {
            if (min >= center || center >= max) throw new IllegalArgumentException("需要满足最小值 < 中点 < 最大值");
            this.min = min;
            this.center = center;
            this.max = max;
        }

        float normalize(int value) {
            int span = value < center ? center - min : max - center;
            return Math.max(-1f, Math.min(1f, (float) (value - center) / span));
        }
    }

    private static final ReportFormat SAMPLE = ReportFormat.fixed(5, "14 01");
    private final ReportStreamDecoder packed = new ReportStreamDecoder(SAMPLE, this::readPacked);
    private final S05AxisDecoder s05 = new S05AxisDecoder(this::readS05);
    private long previousNs = -1;
    private Format calibratedType;
    private Range xRange, yRange;
    private int minX, maxX, minY, maxY;
    private boolean sampleFraming;
    private boolean readingHeader;

    Format format = Format.AUTO_LEFT;
    Format valueType;
    int xOffset, yOffset = 1;
    boolean invertX, invertY, hasPoint, calibrating;
    int rawX, rawY;
    float x, y;
    long intervalNs = -1;

    void channelChanged() {
        format = Format.AUTO_LEFT;
        xOffset = 0;
        yOffset = 1;
        invertX = invertY = false;
        sampleFraming = false;
        calibratedType = valueType = null;
        beginSegment();
    }

    void framing(ReportFormat rule) {
        if (rule.enabled() && format.width > 0 && Math.max(xOffset, yOffset) + format.width > rule.bytesPerReport) {
            channelChanged();
        }
        sampleFraming = rule.bytesPerReport == 5 && "14 01".equals(rule.prefixHex());
    }

    void beginSegment() {
        discardPending();
        hasPoint = false;
        previousNs = intervalNs = -1;
    }

    void discardPending() {
        packed.discardPending();
        s05.reset();
        readingHeader = false;
        calibrating = false;
    }

    // Called once per delivery, even when the delivery contains several logical reports.
    void packet(long timestampNs, byte[] payload, boolean framed) {
        intervalNs = previousNs < 0 ? -1 : timestampNs - previousNs;
        previousNs = timestampNs;
        // Protocol-specific decoders see the original byte stream, even with a counting rule.
        if (format == Format.PACKED_12 || (format == Format.AUTO_LEFT && (sampleFraming || matchesPacked(payload)))) {
            packed.accept(payload);
        } else if (format.automatic()) {
            s05.accept(payload);
        } else if (!framed) {
            // Manual offsets 3/4 are also used on generic devices. Split only a
            // complete batch of verified MB05 reports, never arbitrary raw bytes.
            if (format == Format.U8 && xOffset == 2 && yOffset == 3 && isMb05Batch(payload)) {
                for (int i = 0; i < payload.length; i += S05AxisDecoder.MB05_SIZE) {
                    point(Format.U8, payload[i + 2] & 255, payload[i + 3] & 255);
                }
            } else {
                report(payload);
            }
        }
    }

    private static boolean isMb05Batch(byte[] payload) {
        int size = S05AxisDecoder.MB05_SIZE;
        if (payload.length < 2 * size || payload.length % size != 0) return false;
        for (int i = 0; i < payload.length; i += size) {
            if (!S05AxisDecoder.isMb05Stick(payload, i)) return false;
        }
        return true;
    }

    // In automatic mode, require a header at each five-byte boundary. Other messages
    // on the same Notify channel can contain the same two bytes inside their payload.
    private boolean matchesPacked(byte[] payload) {
        if (payload.length == 0 || s05.hasPendingFrame()) return false;
        int pending = packed.pendingBytes();
        if (pending > 0 && matchesPackedBoundaries(payload, pending)) return true;
        if (pending > 0) packed.discardPending();
        return matchesPackedBoundaries(payload, 0);
    }

    private static boolean matchesPackedBoundaries(byte[] data, int pending) {
        if (pending == 1 && data[0] != 1) return false;
        for (int i = pending == 0 ? 0 : SAMPLE.bytesPerReport - pending;
                i < data.length; i += SAMPLE.bytesPerReport) {
            if (data[i] != 0x14 || (i + 1 < data.length && data[i + 1] != 1)) return false;
        }
        return true;
    }

    void report(byte[] report) {
        if (format.width > 0 && Math.max(xOffset, yOffset) + format.width <= report.length) {
            readingHeader = format == Format.U8 && xOffset == 0 && yOffset == 1
                    && S05AxisDecoder.isMb05Stick(report, 0);
            point(format, format.read(report, xOffset), format.read(report, yOffset));
        }
    }

    private void readS05(S05AxisDecoder.Message message, int lx, int ly, int rx, int ry) {
        boolean right = format == Format.AUTO_RIGHT;
        if (right && message == S05AxisDecoder.Message.MB05_LEFT) return;
        Format type = message == S05AxisDecoder.Message.TEST_KEY ? Format.S16_BE : Format.U8;
        point(type, right ? rx : lx, right ? ry : ly);
    }

    private void readPacked(byte[] report) {
        // Trial layout inferred from the sample. The middle byte carries both high nibbles.
        int shared = report[3] & 255;
        point(Format.PACKED_12, (report[2] & 255) | ((shared & 15) << 8),
                (report[4] & 255) | ((shared & 240) << 4));
    }

    void configure(Format next, int firstX, int firstY, boolean flipX, boolean flipY, int reportLength) {
        if (next.width > 0) {
            if (firstX < 0 || firstY < 0 || Math.max(firstX, firstY) > reportLength - next.width) {
                throw new IllegalArgumentException("轴字节位置超出报告长度");
            }
            if (Math.abs(firstX - firstY) < next.width) throw new IllegalArgumentException("X、Y 字节不能重叠");
        }
        if (next != format || (next.width > 0 && (firstX != xOffset || firstY != yOffset))) {
            discardPending();
            hasPoint = false;
            calibratedType = null;
            valueType = next.automatic() ? null : next;
        }
        format = next;
        xOffset = firstX;
        yOffset = firstY;
        invertX = flipX;
        invertY = flipY;
        if (hasPoint) normalize();
    }

    private void point(Format type, int horizontal, int vertical) {
        if (hasPoint && valueType != type) calibrating = false;
        valueType = type;
        rawX = horizontal;
        rawY = vertical;
        hasPoint = true;
        if (calibrating) {
            minX = Math.min(minX, rawX);
            maxX = Math.max(maxX, rawX);
            minY = Math.min(minY, rawY);
            maxY = Math.max(maxY, rawY);
        }
        normalize();
    }

    private void normalize() {
        if (valueType == calibratedType) {
            x = xRange.normalize(rawX);
            y = yRange.normalize(rawY);
        } else {
            int center = valueType.center();
            x = (float) (rawX - center) / (rawX < center ? center - valueType.min : valueType.max - center);
            y = (float) (rawY - center) / (rawY < center ? center - valueType.min : valueType.max - center);
        }
        if (invertX) x = -x;
        if (invertY) y = -y;
    }

    Range range(boolean horizontal) {
        if (valueType == null) return null;
        if (valueType == calibratedType) return horizontal ? xRange : yRange;
        return new Range(valueType.min, valueType.center(), valueType.max);
    }

    void startCalibration() {
        if (readingHeader) throw new IllegalArgumentException(calibrationProblem());
        // A controller may stay silent at rest, or the last point may still be on the rim.
        minX = hasPoint ? rawX : Integer.MAX_VALUE;
        maxX = hasPoint ? rawX : Integer.MIN_VALUE;
        minY = hasPoint ? rawY : Integer.MAX_VALUE;
        maxY = hasPoint ? rawY : Integer.MIN_VALUE;
        calibrating = true;
    }

    String calibrationProblem() {
        if (readingHeader) return "读到了 A5 01 包头，请选自动左轴或改为 X 第 3、Y 第 4 字节";
        if (!calibrating) return null;
        if (!hasPoint) return "请拨动摇杆，等待首个坐标";
        int threshold = Math.max(2, (valueType.max - valueType.min) / 1024);
        boolean flatX = maxX - minX < 2 * threshold;
        boolean flatY = maxY - minY < 2 * threshold;
        if (flatX && flatY) return "坐标未明显变化，请沿外圈转动或检查字节位置";
        if (flatX) return "X 轴变化不足，请左右推动或检查 X 字节";
        if (flatY) return "Y 轴变化不足，请上下推动或检查 Y 字节";
        // Avoid committing a held edge as neutral. Allow asymmetric travel on either side.
        if (!nearMiddle(rawX, minX, maxX, threshold) || !nearMiddle(rawY, minY, maxY, threshold)) {
            return "请沿外圈转动，松手回中后再点完成";
        }
        return null;
    }

    private static boolean nearMiddle(int value, int min, int max, int threshold) {
        int margin = Math.max(threshold, (max - min) / 4);
        return value - min >= margin && max - value >= margin;
    }

    void finishCalibration() {
        if (!calibrating) throw new IllegalArgumentException("请重新开始校准");
        String problem = calibrationProblem();
        if (problem != null) throw new IllegalArgumentException(problem);
        setRanges(new Range(minX, rawX, maxX), new Range(minY, rawY, maxY));
    }

    void setRanges(Range horizontal, Range vertical) {
        if (valueType == null || Math.min(horizontal.min, vertical.min) < valueType.min
                || Math.max(horizontal.max, vertical.max) > valueType.max) {
            throw new IllegalArgumentException("范围超出当前坐标编码");
        }
        xRange = horizontal;
        yRange = vertical;
        calibratedType = valueType;
        calibrating = false;
        if (hasPoint) normalize();
    }
}
