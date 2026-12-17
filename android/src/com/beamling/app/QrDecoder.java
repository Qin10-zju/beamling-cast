package com.beamling.app;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/** 纯 Java 二维码解码器（ZXing core）：输入相机 Y 平面，按传感器角度旋转后解码；可在 JVM 单测。 */
final class QrDecoder {
    private final QRCodeReader reader = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);

    QrDecoder() {
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
    }

    /** 解码失败返回 null（不抛异常）。rotationDegrees 为顺时针旋转角度（0/90/180/270）。 */
    String decode(byte[] y, int w, int h, int rotationDegrees) {
        try {
            if (y == null || w <= 0 || h <= 0 || y.length < w * h) return null;
            byte[] img = y;
            int iw = w, ih = h;
            if (rotationDegrees == 90 || rotationDegrees == 180 || rotationDegrees == 270) {
                img = rotateY(y, w, h, rotationDegrees);
                if (rotationDegrees == 90 || rotationDegrees == 270) { iw = h; ih = w; }
            }
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(img, iw, ih, 0, 0, iw, ih, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result r = reader.decode(bitmap, hints);
            return r == null ? null : r.getText();
        } catch (Exception e) {
            return null;
        } finally {
            try { reader.reset(); } catch (Exception ignore) { }
        }
    }

    /** 把 Y 平面顺时针旋转 degrees 度（90/180/270），返回旋转后的亮度平面 */
    static byte[] rotateY(byte[] src, int w, int h, int degrees) {
        byte[] dst = new byte[w * h];
        if (degrees == 90) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    dst[x * h + (h - 1 - y)] = src[row + x];
                }
            }
        } else if (degrees == 180) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                int drow = (h - 1 - y) * w;
                for (int x = 0; x < w; x++) {
                    dst[drow + (w - 1 - x)] = src[row + x];
                }
            }
        } else if (degrees == 270) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    dst[(w - 1 - x) * h + y] = src[row + x];
                }
            }
        } else {
            System.arraycopy(src, 0, dst, 0, w * h);
        }
        return dst;
    }
}
