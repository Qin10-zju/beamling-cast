package com.beamling.app;

/**
 * 极简 QR Code 生成器（纯 Java，无第三方依赖）。
 *
 * 能力范围：Byte 模式（UTF-8 字符串）、纠错等级 M、版本 1–10（自动选最小可容纳版本）、
 * 掩码 0–7 按惩罚分自动选择。用于接收端等待页「手机扫码安装」二维码。
 *
 * 结构参考 ISO/IEC 18004：功能图形（定位/校正/时序/格式/版本信息）+ 数据区 Z 字形填充 +
 * Reed–Solomon GF(256) 纠错 + 块交织。
 */
final class QrCode {

    /** 纠错等级 M（format bits = 0b00）。表项：[每块纠错码字数, 组1块数, 组1数据码字, 组2块数, 组2数据码字] */
    private static final int[][] SPEC_M = {
            // version 1..10
            {10, 1, 16, 0, 0},
            {16, 1, 28, 0, 0},
            {26, 1, 44, 0, 0},
            {18, 2, 32, 0, 0},
            {24, 2, 43, 0, 0},
            {16, 4, 27, 0, 0},
            {18, 4, 31, 0, 0},
            {22, 2, 38, 2, 39},
            {22, 3, 36, 2, 37},
            {26, 4, 43, 1, 44},
    };

    /** 各版本的校正图形中心坐标 */
    private static final int[][] ALIGN = {
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50},
    };

    private static final int FORMAT_BITS_M = 0; // M 级格式位
    private static final int MAX_VERSION = SPEC_M.length;

    private final int size;
    private final boolean[][] modules;
    private final boolean[][] isFunction;
    private int mask = -1;

    private QrCode(int version) {
        this.size = version * 4 + 17;
        this.modules = new boolean[size][size];
        this.isFunction = new boolean[size][size];
    }

    int size() { return size; }

    boolean isDark(int x, int y) { return modules[y][x]; }

    /**
     * 生成矩阵；内容过长（> 版本 10-M 容量，约 213 字节）时返回 null。
     */
    static QrCode encode(String text) {
        byte[] data;
        try { data = text.getBytes("UTF-8"); }
        catch (Exception e) { return null; }

        int version = -1;
        int[] spec = null;
        int dataCodewords = 0;
        for (int v = 1; v <= MAX_VERSION; v++) {
            int[] s = SPEC_M[v - 1];
            int dcw = s[1] * s[2] + s[3] * s[4];
            int countBits = v <= 9 ? 8 : 16;
            if (4 + countBits + data.length * 8 <= dcw * 8) {
                version = v;
                spec = s;
                dataCodewords = dcw;
                break;
            }
        }
        if (version < 0) return null;

        // ---- 比特流：模式(0100) + 字符数 + 数据 + 结束符 + 填充 ----
        int[] bits = new int[dataCodewords * 8];
        int bi = 0;
        bi = appendBits(bits, bi, 0b0100, 4);
        bi = appendBits(bits, bi, data.length, version <= 9 ? 8 : 16);
        for (byte b : data) bi = appendBits(bits, bi, b & 0xFF, 8);
        int capacityBits = dataCodewords * 8;
        int term = Math.min(4, capacityBits - bi);
        bi = appendBits(bits, bi, 0, term);
        bi = appendBits(bits, bi, 0, (8 - bi % 8) % 8);
        for (int pad = 0xEC; bi < capacityBits; pad ^= 0xEC ^ 0x11) bi = appendBits(bits, bi, pad, 8);

        int[] dataCw = new int[dataCodewords];
        for (int i = 0; i < dataCodewords; i++) {
            int v = 0;
            for (int j = 0; j < 8; j++) v = (v << 1) | bits[i * 8 + j];
            dataCw[i] = v;
        }

        // ---- 分块 + RS 纠错 + 交织 ----
        int eccPerBlock = spec[0];
        int g1Blocks = spec[1], g1Len = spec[2], g2Blocks = spec[3], g2Len = spec[4];
        int numBlocks = g1Blocks + g2Blocks;
        int[] divisor = rsDivisor(eccPerBlock);
        int[][] blocks = new int[numBlocks][];
        int[][] eccs = new int[numBlocks][];
        int k = 0;
        for (int i = 0; i < numBlocks; i++) {
            int len = i < g1Blocks ? g1Len : g2Len;
            int[] dat = new int[len];
            System.arraycopy(dataCw, k, dat, 0, len);
            k += len;
            blocks[i] = dat;
            eccs[i] = rsRemainder(dat, divisor);
        }
        int total = dataCodewords + eccPerBlock * numBlocks;
        int[] all = new int[total];
        int idx = 0;
        int maxLen = Math.max(g1Len, g2Len);
        for (int i = 0; i < maxLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < blocks[b].length) all[idx++] = blocks[b][i];
            }
        }
        for (int i = 0; i < eccPerBlock; i++) {
            for (int b = 0; b < numBlocks; b++) all[idx++] = eccs[b][i];
        }

        // ---- 画功能图形 + 数据 + 选掩码 ----
        QrCode qr = new QrCode(version);
        qr.drawFunctionPatterns(version);
        qr.drawCodewords(all);
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        for (int m = 0; m < 8; m++) {
            qr.applyMask(m);
            qr.drawFormatBits(m);
            int p = qr.penalty();
            if (p < bestPenalty) {
                bestPenalty = p;
                bestMask = m;
            }
            qr.applyMask(m); // 还原
        }
        qr.mask = bestMask;
        qr.applyMask(bestMask);
        qr.drawFormatBits(bestMask);
        return qr;
    }

    // ---------- 比特工具 ----------
    private static int appendBits(int[] buf, int pos, int val, int len) {
        for (int i = len - 1; i >= 0; i--) {
            if (pos < buf.length) buf[pos] = (val >>> i) & 1;
            pos++;
        }
        return pos;
    }

    private static boolean bit(int v, int i) { return ((v >>> i) & 1) != 0; }

    // ---------- 图形 ----------
    private void setFunction(int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private void drawFunctionPatterns(int version) {
        // 定位图形（含分隔区）
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);

        // 时序图形
        for (int i = 0; i < size; i++) {
            if (!isFunction[6][i]) setFunction(i, 6, i % 2 == 0);
            if (!isFunction[i][6]) setFunction(6, i, i % 2 == 0);
        }

        // 校正图形
        int[] pos = ALIGN[version - 1];
        for (int i = 0; i < pos.length; i++) {
            for (int j = 0; j < pos.length; j++) {
                boolean corner = (i == 0 && j == 0)
                        || (i == 0 && j == pos.length - 1)
                        || (i == pos.length - 1 && j == 0);
                if (!corner) drawAlignment(pos[i], pos[j]);
            }
        }

        // 格式信息占位（先用掩码 0 画一遍，最终掩码确定后再覆盖）
        drawFormatBits(0);

        // 版本信息（版本 ≥ 7）
        if (version >= 7) {
            int rem = version;
            for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
            int bits = version << 12 | rem;
            for (int i = 0; i < 18; i++) {
                boolean b = bit(bits, i);
                int a = size - 11 + i % 3;
                int c = i / 3;
                setFunction(a, c, b);
                setFunction(c, a, b);
            }
        }
    }

    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x < 0 || x >= size || y < 0 || y >= size) continue;
                int d = Math.max(Math.abs(dx), Math.abs(dy));
                // d=3 外圈黑，d=2 白，d≤1 中心 3×3 黑，d=4 分隔区白
                setFunction(x, y, d != 2 && d != 4);
            }
        }
    }

    private void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int d = Math.max(Math.abs(dx), Math.abs(dy));
                setFunction(cx + dx, cy + dy, d != 1);
            }
        }
    }

    private void drawFormatBits(int msk) {
        int data = FORMAT_BITS_M << 3 | msk;
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = (data << 10 | rem) ^ 0x5412;

        // 第一份：左上
        for (int i = 0; i <= 5; i++) setFunction(8, i, bit(bits, i));
        setFunction(8, 7, bit(bits, 6));
        setFunction(8, 8, bit(bits, 7));
        setFunction(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) setFunction(14 - i, 8, bit(bits, i));

        // 第二份：右上 + 左下
        for (int i = 0; i < 8; i++) setFunction(size - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) setFunction(8, size - 15 + i, bit(bits, i));
        setFunction(8, size - 8, true); // 固定黑模块
    }

    private void drawCodewords(int[] data) {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!isFunction[y][x] && i < data.length * 8) {
                        modules[y][x] = bit(data[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private void applyMask(int msk) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunction[y][x]) continue;
                boolean invert;
                switch (msk) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: invert = x * y % 2 + x * y % 3 == 0; break;
                    case 6: invert = (x * y % 2 + x * y % 3) % 2 == 0; break;
                    case 7: invert = ((x + y) % 2 + x * y % 3) % 2 == 0; break;
                    default: invert = false;
                }
                if (invert) modules[y][x] = !modules[y][x];
            }
        }
    }

    /** 掩码惩罚分（简化版四条规则，够用即可；任何合法掩码都可被识别） */
    private int penalty() {
        int score = 0;
        // 规则 1：行/列连续同色 ≥5
        for (int y = 0; y < size; y++) score += runPenalty(y, true);
        for (int x = 0; x < size; x++) score += runPenalty(x, false);
        // 规则 2：2×2 同色块
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) score += 3;
            }
        }
        // 规则 3：类似定位图形的 1:1:3:1:1 + 4 白
        for (int y = 0; y < size; y++) {
            StringBuilder sb = new StringBuilder();
            for (int x = 0; x < size; x++) sb.append(modules[y][x] ? '1' : '0');
            String row = sb.toString();
            score += 40 * (countOcc(row, "10111010000") + countOcc(row, "00001011101"));
        }
        for (int x = 0; x < size; x++) {
            StringBuilder sb = new StringBuilder();
            for (int y = 0; y < size; y++) sb.append(modules[y][x] ? '1' : '0');
            String col = sb.toString();
            score += 40 * (countOcc(col, "10111010000") + countOcc(col, "00001011101"));
        }
        // 规则 4：深色比例偏离 50%
        int dark = 0;
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) if (modules[y][x]) dark++;
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total; // 5% 步进
        score += 10 * k;
        return score;
    }

    private int runPenalty(int fixed, boolean row) {
        int score = 0;
        int runColor = -1;
        int runLen = 0;
        for (int i = 0; i < size; i++) {
            boolean c = row ? modules[fixed][i] : modules[i][fixed];
            if (i == 0) { runColor = c ? 1 : 0; runLen = 1; continue; }
            if ((c ? 1 : 0) == runColor) {
                runLen++;
            } else {
                if (runLen >= 5) score += 3 + (runLen - 5);
                runColor = c ? 1 : 0;
                runLen = 1;
            }
        }
        if (runLen >= 5) score += 3 + (runLen - 5);
        return score;
    }

    private static int countOcc(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i++; }
        return n;
    }

    // ---------- Reed–Solomon ----------
    private static int rsMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static int[] rsDivisor(int degree) {
        int[] result = new int[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < result.length; j++) {
                result[j] = rsMultiply(result[j], root);
                if (j + 1 < result.length) result[j] ^= result[j + 1];
            }
            root = rsMultiply(root, 0x02);
        }
        return result;
    }

    private static int[] rsRemainder(int[] data, int[] divisor) {
        int[] result = new int[divisor.length];
        for (int b : data) {
            int factor = b ^ result[0];
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) result[i] ^= rsMultiply(divisor[i], factor);
        }
        return result;
    }

    /** 调试/自检：转成 0/1 文本 */
    String toAscii() {
        StringBuilder sb = new StringBuilder();
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) sb.append(modules[y][x] ? '1' : '0');
            sb.append('\n');
        }
        return sb.toString();
    }
}
