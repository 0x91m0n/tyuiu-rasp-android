package ru.tyuiu.rasp;

import android.media.Image;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Fast QR code decoder operating on Camera2 YUV_420_888 luminance planes via ZXing. */
final class QrDecoder {
    private final QRCodeReader reader = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints;
    private byte[] scratch = new byte[0];
    private int frameCounter;

    QrDecoder() {
        var map = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        map.put(DecodeHintType.POSSIBLE_FORMATS, List.of(BarcodeFormat.QR_CODE));
        map.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        map.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        hints = Map.copyOf(map);
    }

    String decode(Image image) {
        if (image == null) return null;
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= 0 || height <= 0) return null;
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) return null;
        byte[] luma = extractLuma(planes[0].getBuffer(), width, height, planes[0].getRowStride(), planes[0].getPixelStride());
        return decodeLuma(luma, width, height);
    }

    String decodeLuma(byte[] luma, int width, int height) {
        if (luma == null || width <= 0 || height <= 0 || luma.length < width * height) return null;
        int frame = frameCounter++;
        // Try the central region first (faster and avoids noisy auditorium edges).
        int cropSize = Math.max(64, (int) (Math.min(width, height) * 0.80f));
        int left = (width - cropSize) / 2;
        int top = (height - cropSize) / 2;

        LuminanceSource center = new PlanarYUVLuminanceSource(luma, width, height, left, top, cropSize, cropSize, false);
        String decoded = tryDecode(center, false);
        if (decoded != null) return decoded;

        // On alternating frames, try full frame and histogram/inverted passes for bright projector screens.
        if (frame % 2 == 0) {
            LuminanceSource full = new PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false);
            decoded = tryDecode(full, false);
            if (decoded != null) return decoded;
        } else {
            decoded = tryDecode(center, true);
            if (decoded != null) return decoded;
            if (frame % 4 == 3) {
                decoded = tryDecode(center.invert(), false);
                if (decoded != null) return decoded;
            }
        }
        return null;
    }

    private String tryDecode(LuminanceSource source, boolean globalHistogram) {
        try {
            var bitmap = new BinaryBitmap(globalHistogram
                    ? new GlobalHistogramBinarizer(source)
                    : new HybridBinarizer(source));
            Result result = reader.decode(bitmap, hints);
            return result == null ? null : result.getText();
        } catch (ReaderException ignored) {
            return null;
        } finally {
            reader.reset();
        }
    }

    private byte[] extractLuma(ByteBuffer buffer, int width, int height, int rowStride, int pixelStride) {
        int needed = width * height;
        if (scratch.length < needed) scratch = new byte[needed];
        ByteBuffer source = buffer.duplicate();
        source.clear();
        if (pixelStride == 1 && rowStride == width) {
            source.get(scratch, 0, needed);
            return scratch;
        }
        int limit = source.limit();
        for (int row = 0; row < height; row++) {
            int rowStart = row * rowStride;
            int destStart = row * width;
            if (pixelStride == 1) {
                int readable = Math.min(width, Math.max(0, limit - rowStart));
                if (readable > 0) {
                    source.position(rowStart);
                    source.get(scratch, destStart, readable);
                }
            } else {
                for (int col = 0; col < width; col++) {
                    int idx = rowStart + col * pixelStride;
                    scratch[destStart + col] = idx < limit ? source.get(idx) : 0;
                }
            }
        }
        return scratch;
    }
}
