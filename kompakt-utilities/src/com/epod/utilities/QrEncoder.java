package com.epod.utilities;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Pure Java 11 ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level M, Versions 1..10).
 * Zero Android or third-party dependencies.
 */
public final class QrEncoder {

    // Total codewords (data + EC) for Versions 1..10 (index = version, 0 unused)
    private static final int[] TOTAL_CODEWORDS = {
        0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346
    };

    // ECC Level M: EC codewords per block for Versions 1..10
    private static final int[] EC_CODEWORDS_PER_BLOCK_M = {
        0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26
    };

    // ECC Level M: number of error-correction blocks for Versions 1..10
    private static final int[] NUM_BLOCKS_M = {
        0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5
    };

    // Alignment pattern center coordinates for Versions 1..10
    private static final int[][] ALIGNMENT_POSITIONS = {
        {},
        {},
        {6, 18},
        {6, 22},
        {6, 26},
        {6, 30},
        {6, 34},
        {6, 22, 38},
        {6, 24, 42},
        {6, 26, 46},
        {6, 28, 50}
    };

    // ECC Level M format bits = 0b00
    private static final int EC_FORMAT_BITS_M = 0;

    private QrEncoder() {}

    /**
     * Encodes the given UTF-8 string into a square QR Code boolean matrix
     * where {@code true} represents a dark module and {@code false} represents a light module.
     *
     * @param text UTF-8 payload (up to 213 bytes for Version 10-M)
     * @return N x N matrix ({@code matrix[y][x]})
     * @throws IllegalArgumentException if text is null or exceeds Version 10-M capacity
     */
    public static boolean[][] encode(String text) {
        if (text == null) {
            throw new IllegalArgumentException("QR text must not be null");
        }
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);

        int version = selectVersion(payload.length);
        int totalCodewords = TOTAL_CODEWORDS[version];
        int ecPerBlock = EC_CODEWORDS_PER_BLOCK_M[version];
        int numBlocks = NUM_BLOCKS_M[version];
        int dataCodewords = totalCodewords - ecPerBlock * numBlocks;

        byte[] dataBytes = buildDataCodewords(payload, version, dataCodewords);
        byte[] allCodewords = addEccAndInterleave(dataBytes, ecPerBlock, numBlocks);

        int size = 17 + 4 * version;
        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunction = new boolean[size][size];

        drawFunctionPatterns(modules, isFunction, version, size);
        drawCodewords(modules, isFunction, allCodewords, size);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            applyMask(modules, isFunction, mask, size);
            drawFormatBits(modules, isFunction, mask, size);
            int penalty = computePenalty(modules, size);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
            }
            // Undo mask before trying the next one
            applyMask(modules, isFunction, mask, size);
        }

        applyMask(modules, isFunction, bestMask, size);
        drawFormatBits(modules, isFunction, bestMask, size);
        return modules;
    }

    private static int selectVersion(int byteLen) {
        for (int v = 1; v <= 10; v++) {
            int dataCodewords = TOTAL_CODEWORDS[v] - EC_CODEWORDS_PER_BLOCK_M[v] * NUM_BLOCKS_M[v];
            int countBits = (v <= 9) ? 8 : 16;
            int requiredBits = 4 + countBits + byteLen * 8;
            if (requiredBits <= dataCodewords * 8) {
                return v;
            }
        }
        throw new IllegalArgumentException("Payload too long for QR Versions 1..10 (ECC M): " + byteLen + " bytes");
    }

    private static byte[] buildDataCodewords(byte[] payload, int version, int dataCodewords) {
        BitBuffer bits = new BitBuffer(dataCodewords * 8);
        // Mode indicator: Byte mode = 0100
        bits.append(0x4, 4);
        // Character count indicator: 8 bits for v1..9, 16 bits for v10
        int countBits = (version <= 9) ? 8 : 16;
        bits.append(payload.length, countBits);
        // Payload bytes
        for (byte b : payload) {
            bits.append(b & 0xFF, 8);
        }
        // Terminator (up to 4 zero bits)
        int capacityBits = dataCodewords * 8;
        int termLen = Math.min(4, capacityBits - bits.length);
        bits.append(0, termLen);
        // Pad to byte boundary
        int padZero = (8 - (bits.length % 8)) % 8;
        bits.append(0, padZero);
        // Alternating pad codewords 0xEC, 0x11
        int padByte = 0xEC;
        while (bits.length < capacityBits) {
            bits.append(padByte, 8);
            padByte = (padByte == 0xEC) ? 0x11 : 0xEC;
        }
        return bits.toByteArray();
    }

    private static byte[] addEccAndInterleave(byte[] data, int ecPerBlock, int numBlocks) {
        int shortBlockLen = data.length / numBlocks;
        int numLongBlocks = data.length % numBlocks;
        int numShortBlocks = numBlocks - numLongBlocks;

        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] ecBlocks = new byte[numBlocks][];
        byte[] gen = reedSolomonGenerator(ecPerBlock);

        int offset = 0;
        for (int i = 0; i < numBlocks; i++) {
            int len = shortBlockLen + (i >= numShortBlocks ? 1 : 0);
            dataBlocks[i] = Arrays.copyOfRange(data, offset, offset + len);
            ecBlocks[i] = reedSolomonRemainder(dataBlocks[i], gen);
            offset += len;
        }

        byte[] result = new byte[data.length + numBlocks * ecPerBlock];
        int idx = 0;
        int maxDataLen = shortBlockLen + (numLongBlocks > 0 ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < dataBlocks[b].length) {
                    result[idx++] = dataBlocks[b][i];
                }
            }
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (int b = 0; b < numBlocks; b++) {
                result[idx++] = ecBlocks[b][i];
            }
        }
        return result;
    }

    private static byte[] reedSolomonGenerator(int degree) {
        byte[] poly = new byte[degree];
        poly[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                poly[j] = (byte) gfMultiply(poly[j] & 0xFF, root);
                if (j + 1 < degree) {
                    poly[j] ^= poly[j + 1];
                }
            }
            root = gfMultiply(root, 0x02);
        }
        return poly;
    }

    private static byte[] reedSolomonRemainder(byte[] data, byte[] gen) {
        int degree = gen.length;
        byte[] rem = new byte[degree];
        for (byte b : data) {
            int factor = (b ^ rem[0]) & 0xFF;
            System.arraycopy(rem, 1, rem, 0, degree - 1);
            rem[degree - 1] = 0;
            for (int i = 0; i < degree; i++) {
                rem[i] ^= (byte) gfMultiply(gen[i] & 0xFF, factor);
            }
        }
        return rem;
    }

    private static int gfMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static void drawFunctionPatterns(boolean[][] modules, boolean[][] isFunction, int version, int size) {
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFunction(modules, isFunction, 6, i, i % 2 == 0);
            setFunction(modules, isFunction, i, 6, i % 2 == 0);
        }

        // Finder patterns + 1-module white separators
        drawFinderPattern(modules, isFunction, 3, 3, size);
        drawFinderPattern(modules, isFunction, size - 4, 3, size);
        drawFinderPattern(modules, isFunction, 3, size - 4, size);

        // Alignment patterns
        int[] align = ALIGNMENT_POSITIONS[version];
        for (int cy : align) {
            for (int cx : align) {
                if ((cx == 6 && cy == 6)
                        || (cx == 6 && cy == size - 7)
                        || (cx == size - 7 && cy == 6)) {
                    continue;
                }
                drawAlignmentPattern(modules, isFunction, cx, cy);
            }
        }

        // Reserve format info modules (actual bits written after mask selection)
        drawFormatBits(modules, isFunction, 0, size);

        // Version info (Versions 7+)
        if (version >= 7) {
            drawVersionBits(modules, isFunction, version, size);
        }
    }

    private static void drawFinderPattern(boolean[][] modules, boolean[][] isFunction, int cx, int cy, int size) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    boolean dark = (dist != 2 && dist != 4);
                    setFunction(modules, isFunction, x, y, dark);
                }
            }
        }
    }

    private static void drawAlignmentPattern(boolean[][] modules, boolean[][] isFunction, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunction(modules, isFunction, cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private static void drawFormatBits(boolean[][] modules, boolean[][] isFunction, int mask, int size) {
        int data = (EC_FORMAT_BITS_M << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        // First copy around top-left finder
        for (int i = 0; i <= 5; i++) {
            setFunction(modules, isFunction, 8, i, ((bits >>> i) & 1) != 0);
        }
        setFunction(modules, isFunction, 8, 7, ((bits >>> 6) & 1) != 0);
        setFunction(modules, isFunction, 8, 8, ((bits >>> 7) & 1) != 0);
        setFunction(modules, isFunction, 7, 8, ((bits >>> 8) & 1) != 0);
        for (int i = 9; i < 15; i++) {
            setFunction(modules, isFunction, 14 - i, 8, ((bits >>> i) & 1) != 0);
        }

        // Second copy split across top-right and bottom-left
        for (int i = 0; i < 8; i++) {
            setFunction(modules, isFunction, size - 1 - i, 8, ((bits >>> i) & 1) != 0);
        }
        for (int i = 8; i < 15; i++) {
            setFunction(modules, isFunction, 8, size - 15 + i, ((bits >>> i) & 1) != 0);
        }
        // Dark module
        setFunction(modules, isFunction, 8, size - 8, true);
    }

    private static void drawVersionBits(boolean[][] modules, boolean[][] isFunction, int version, int size) {
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = (version << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = ((bits >>> i) & 1) != 0;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            setFunction(modules, isFunction, a, b, bit);
            setFunction(modules, isFunction, b, a, bit);
        }
    }

    private static void drawCodewords(boolean[][] modules, boolean[][] isFunction, byte[] data, int size) {
        int bitIdx = 0;
        int totalBits = data.length * 8;
        boolean upward = true;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5;
            }
            for (int vert = 0; vert < size; vert++) {
                int y = upward ? (size - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!isFunction[y][x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = (((data[bitIdx >>> 3] & 0xFF) >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        modules[y][x] = dark;
                    }
                }
            }
            upward = !upward;
        }
    }

    private static void applyMask(boolean[][] modules, boolean[][] isFunction, int mask, int size) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunction[y][x]) {
                    continue;
                }
                boolean invert;
                switch (mask) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: invert = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: invert = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    case 7: invert = ((x + y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: invert = false; break;
                }
                if (invert) {
                    modules[y][x] = !modules[y][x];
                }
            }
        }
    }

    private static int computePenalty(boolean[][] m, int size) {
        int penalty = 0;

        // Rule 1: Runs of 5+ same-colored modules in rows and columns
        for (int y = 0; y < size; y++) {
            int runLen = 1;
            for (int x = 1; x < size; x++) {
                if (m[y][x] == m[y][x - 1]) {
                    runLen++;
                    if (runLen == 5) {
                        penalty += 3;
                    } else if (runLen > 5) {
                        penalty += 1;
                    }
                } else {
                    runLen = 1;
                }
            }
        }
        for (int x = 0; x < size; x++) {
            int runLen = 1;
            for (int y = 1; y < size; y++) {
                if (m[y][x] == m[y - 1][x]) {
                    runLen++;
                    if (runLen == 5) {
                        penalty += 3;
                    } else if (runLen > 5) {
                        penalty += 1;
                    }
                } else {
                    runLen = 1;
                }
            }
        }

        // Rule 2: 2x2 blocks of same color
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) {
                    penalty += 3;
                }
            }
        }

        // Rule 3: Finder-like 1:1:3:1:1 patterns with 4 light modules on either side
        for (int y = 0; y < size; y++) {
            for (int x = 0; x <= size - 11; x++) {
                if (matchesFinderLikeRow(m, y, x)) {
                    penalty += 40;
                }
            }
        }
        for (int x = 0; x < size; x++) {
            for (int y = 0; y <= size - 11; y++) {
                if (matchesFinderLikeCol(m, x, y)) {
                    penalty += 40;
                }
            }
        }

        // Rule 4: Balance of dark and light modules
        int dark = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (m[y][x]) {
                    dark++;
                }
            }
        }
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        penalty += k * 10;

        return penalty;
    }

    private static boolean matchesFinderLikeRow(boolean[][] m, int y, int x) {
        // 10111010000 or 00001011101
        boolean p1 = m[y][x] && !m[y][x + 1] && m[y][x + 2] && m[y][x + 3] && m[y][x + 4]
                && !m[y][x + 5] && m[y][x + 6] && !m[y][x + 7] && !m[y][x + 8] && !m[y][x + 9] && !m[y][x + 10];
        boolean p2 = !m[y][x] && !m[y][x + 1] && !m[y][x + 2] && !m[y][x + 3] && m[y][x + 4]
                && !m[y][x + 5] && m[y][x + 6] && m[y][x + 7] && m[y][x + 8] && !m[y][x + 9] && m[y][x + 10];
        return p1 || p2;
    }

    private static boolean matchesFinderLikeCol(boolean[][] m, int x, int y) {
        boolean p1 = m[y][x] && !m[y + 1][x] && m[y + 2][x] && m[y + 3][x] && m[y + 4][x]
                && !m[y + 5][x] && m[y + 6][x] && !m[y + 7][x] && !m[y + 8][x] && !m[y + 9][x] && !m[y + 10][x];
        boolean p2 = !m[y][x] && !m[y + 1][x] && !m[y + 2][x] && !m[y + 3][x] && m[y + 4][x]
                && !m[y + 5][x] && m[y + 6][x] && m[y + 7][x] && m[y + 8][x] && !m[y + 9][x] && m[y + 10][x];
        return p1 || p2;
    }

    private static void setFunction(boolean[][] modules, boolean[][] isFunction, int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private static final class BitBuffer {
        private final byte[] bytes;
        private int length;

        BitBuffer(int capacityBits) {
            this.bytes = new byte[(capacityBits + 7) / 8];
        }

        void append(int val, int numBits) {
            for (int i = numBits - 1; i >= 0; i--) {
                if (((val >>> i) & 1) != 0) {
                    bytes[length >>> 3] |= (byte) (1 << (7 - (length & 7)));
                }
                length++;
            }
        }

        byte[] toByteArray() {
            return bytes;
        }
    }
}
