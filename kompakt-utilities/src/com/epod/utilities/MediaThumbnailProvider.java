package com.epod.utilities;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.util.LruCache;
import android.util.Size;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * On-device thumbnail generator for FileTransferServer using Android API 28+ framework decoders.
 */
public final class MediaThumbnailProvider implements FileTransferServer.ThumbnailProvider {

    private static final int CACHE_BYTES = 4 * 1024 * 1024;
    private static final int JPEG_QUALITY = 75;
    private static final int MAX_CONCURRENT_DECODES = 2;
    private static final String CONTENT_TYPE_JPEG = "image/jpeg";

    private final LruCache<String, byte[]> cache = new LruCache<String, byte[]>(CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, byte[] value) {
            return value != null ? value.length : 0;
        }
    };

    private final Semaphore decodeSemaphore = new Semaphore(MAX_CONCURRENT_DECODES);

    public void clearCache() {
        cache.evictAll();
    }

    @Override
    public FileTransferServer.ThumbnailResult getThumbnail(File file, int maxDimPx) {
        if (file == null || !file.isFile() || maxDimPx <= 0) {
            return null;
        }
        String kind = FileTransferServer.getMediaKind(file.getName());
        if (kind.isEmpty()) {
            return null;
        }

        String canonPath;
        try {
            canonPath = file.getCanonicalPath();
        } catch (IOException e) {
            canonPath = file.getAbsolutePath();
        }
        String key = canonPath + "|" + file.lastModified() + "|" + file.length() + "|" + maxDimPx;

        byte[] cached = cache.get(key);
        if (cached != null) {
            return new FileTransferServer.ThumbnailResult(cached, CONTENT_TYPE_JPEG);
        }

        boolean acquired = false;
        try {
            if (!decodeSemaphore.tryAcquire(3, TimeUnit.SECONDS)) {
                return null;
            }
            acquired = true;

            cached = cache.get(key);
            if (cached != null) {
                return new FileTransferServer.ThumbnailResult(cached, CONTENT_TYPE_JPEG);
            }

            byte[] jpeg;
            if ("image".equals(kind)) {
                jpeg = decodeImageThumbnail(file, maxDimPx);
            } else if ("video".equals(kind)) {
                jpeg = decodeVideoThumbnail(file, maxDimPx);
            } else if ("audio".equals(kind)) {
                jpeg = decodeAudioArtThumbnail(file, maxDimPx);
            } else {
                jpeg = null;
            }

            if (jpeg == null || jpeg.length == 0) {
                return null;
            }
            cache.put(key, jpeg);
            return new FileTransferServer.ThumbnailResult(jpeg, CONTENT_TYPE_JPEG);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (acquired) {
                decodeSemaphore.release();
            }
        }
    }

    private static byte[] decodeImageThumbnail(File file, int maxDimPx) throws IOException {
        ImageDecoder.Source source = ImageDecoder.createSource(file);
        return decodeImageSourceToJpeg(source, maxDimPx);
    }

    private static byte[] decodeAudioArtThumbnail(File file, int maxDimPx) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            byte[] art = retriever.getEmbeddedPicture();
            if (art == null || art.length == 0) {
                return null;
            }
            ImageDecoder.Source source = ImageDecoder.createSource(ByteBuffer.wrap(art));
            return decodeImageSourceToJpeg(source, maxDimPx);
        } finally {
            releaseQuietly(retriever);
        }
    }

    private static byte[] decodeImageSourceToJpeg(ImageDecoder.Source source, int maxDimPx) throws IOException {
        Bitmap bitmap = null;
        try {
            bitmap = ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                Size size = info.getSize();
                int w = size.getWidth();
                int h = size.getHeight();
                if (w > 0 && h > 0 && (w > maxDimPx || h > maxDimPx)) {
                    float scale = Math.min((float) maxDimPx / w, (float) maxDimPx / h);
                    int tw = Math.max(1, Math.round(w * scale));
                    int th = Math.max(1, Math.round(h * scale));
                    decoder.setTargetSize(tw, th);
                }
            });
            return compressJpeg(bitmap);
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private static byte[] decodeVideoThumbnail(File file, int maxDimPx) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        Bitmap frame = null;
        Bitmap scaled = null;
        try {
            retriever.setDataSource(file.getAbsolutePath());
            frame = retriever.getScaledFrameAtTime(
                    -1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxDimPx, maxDimPx);
            if (frame == null) {
                frame = retriever.getFrameAtTime();
            }
            if (frame == null) {
                return null;
            }
            int w = frame.getWidth();
            int h = frame.getHeight();
            if (w > maxDimPx || h > maxDimPx) {
                float scale = Math.min((float) maxDimPx / w, (float) maxDimPx / h);
                int tw = Math.max(1, Math.round(w * scale));
                int th = Math.max(1, Math.round(h * scale));
                scaled = Bitmap.createScaledBitmap(frame, tw, th, true);
                return compressJpeg(scaled);
            }
            return compressJpeg(frame);
        } finally {
            if (scaled != null && scaled != frame && !scaled.isRecycled()) {
                scaled.recycle();
            }
            if (frame != null && !frame.isRecycled()) {
                frame.recycle();
            }
            releaseQuietly(retriever);
        }
    }

    private static byte[] compressJpeg(Bitmap bitmap) {
        if (bitmap == null) {
            return null;
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)) {
            return null;
        }
        return baos.toByteArray();
    }

    private static void releaseQuietly(MediaMetadataRetriever retriever) {
        try {
            retriever.release();
        } catch (Throwable ignored) {
        }
    }
}
