package dev.minendo.scope;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Records video from frames the app has already accepted.
 *
 * The library's own recorder is fed by its internal renderer, which receives every
 * frame including the damaged ones - so a recording made that way keeps the tears the
 * preview has just learned to hide. This encoder is fed by hand instead: only frames
 * that passed the seam check reach it.
 *
 * Frames are handed over as buffers rather than through an input Surface. Drawing onto
 * an encoder Surface needs a hardware canvas, whose render context outlives the
 * Surface when recording stops - which aborts the process with
 * "getFrame() called on a context with no surface". Converting to YUV in Java costs a
 * millisecond or so per frame and has no such failure mode.
 */
final class FrameRecorder {

    private static final String TAG = "MinScope";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int I_FRAME_INTERVAL_S = 1;
    private static final long DEQUEUE_TIMEOUT_US = 10_000;

    private MediaCodec encoder;
    private MediaMuxer muxer;
    private ParcelFileDescriptor descriptor;
    private Uri target;
    private ContentResolver resolver;

    private int width;
    private int height;
    private int trackIndex = -1;
    private boolean muxing;
    private boolean finished;
    private long startNs;
    private int framesWritten;
    private int samplesWritten;
    private int noInputBuffer;

    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

    /**
     * Encoding runs on its own thread: the YUV conversion takes a millisecond or two,
     * and the camera callback that hands us frames must not wait for it. A short queue
     * means a slow encoder drops frames rather than stalling the preview.
     */
    private static final int QUEUE_DEPTH = 2;
    private BlockingQueue<byte[]> pending;
    private Thread writer;
    private volatile boolean running;
    private byte[][] pool;
    private int poolIndex;
    private int queueFull;

    synchronized boolean isRecording() {
        return encoder != null;
    }

    synchronized int framesWritten() {
        return framesWritten;
    }

    /**
     * Opens a new recording. The MediaStore entry is created up front and written
     * through its file descriptor, so no storage permission is involved.
     */
    synchronized void start(ContentResolver contentResolver, String displayName, String album,
                            int frameWidth, int frameHeight, int fps, int bitRate)
            throws IOException {
        if (encoder != null) {
            throw new IllegalStateException("already recording");
        }
        resolver = contentResolver;
        width = frameWidth;
        height = frameHeight;

        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/" + album);
        values.put(MediaStore.Video.Media.IS_PENDING, 1);

        target = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (target == null) {
            throw new IOException("MediaStore refused the insert");
        }
        descriptor = resolver.openFileDescriptor(target, "rw");
        if (descriptor == null) {
            throw new IOException("could not open the new file");
        }

        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_S);

        encoder = MediaCodec.createEncoderByType(MIME);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();

        muxer = new MediaMuxer(descriptor.getFileDescriptor(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

        startNs = System.nanoTime();
        framesWritten = 0;
        samplesWritten = 0;
        noInputBuffer = 0;
        trackIndex = -1;
        muxing = false;
        finished = false;

        pending = new ArrayBlockingQueue<>(QUEUE_DEPTH);
        pool = new byte[QUEUE_DEPTH + 1][width * height * 4];
        poolIndex = 0;
        running = true;
        writer = new Thread(this::writeLoop, "MinScope-encoder");
        writer.start();
        Log.i(TAG, "recorder: started " + width + "x" + height + " @" + fps);
    }

    /** Takes queued frames and pushes them through the encoder. */
    private void writeLoop() {
        while (running) {
            byte[] frame;
            try {
                frame = pending.poll(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (frame == null) {
                continue;
            }
            try {
                encodeOne(frame);
            } catch (Exception e) {
                Log.w(TAG, "recorder: encode failed", e);
            }
        }
    }

    private void encodeOne(byte[] rgba) {
        MediaCodec codec = encoder;
        if (codec == null) {
            return;
        }
        int index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US);
        if (index < 0) {
            if (++noInputBuffer % 30 == 1) {
                Log.w(TAG, "recorder: no input buffer (" + noInputBuffer + ")");
            }
            return;
        }
        Image image = codec.getInputImage(index);
        if (image == null) {
            Log.w(TAG, "recorder: getInputImage returned null");
            codec.queueInputBuffer(index, 0, 0, ptsUs(), 0);
            return;
        }
        fillYuv(image, rgba);
        // The size must cover the YUV planes just written. Passing 0 here tells the
        // encoder the buffer is empty, and it emits nothing at all.
        codec.queueInputBuffer(index, 0, yuvSize(), ptsUs(), 0);
        framesWritten++;
        if (framesWritten == 1) {
            Log.i(TAG, "recorder: first frame encoded");
        }
        drain(false);
    }

    /**
     * Submits one accepted frame, RGBA8888. Called from the camera callback thread;
     * synchronized against stop() so the encoder cannot be torn down mid-write.
     */
    void submit(ByteBuffer rgba) {
        if (!running || finished) {
            return;
        }
        byte[] buf;
        synchronized (this) {
            if (pool == null) {
                return;
            }
            buf = pool[poolIndex];
            poolIndex = (poolIndex + 1) % pool.length;
        }
        rgba.rewind();
        rgba.get(buf, 0, Math.min(buf.length, rgba.remaining()));
        rgba.rewind();
        if (!pending.offer(buf) && ++queueFull % 60 == 1) {
            Log.w(TAG, "recorder: queue full, dropping (" + queueFull + ")");
        }
    }

    /** Bytes in one YUV 4:2:0 frame: full-resolution luma plus quarter-size chroma. */
    private int yuvSize() {
        return width * height * 3 / 2;
    }

    private long ptsUs() {
        return (System.nanoTime() - startNs) / 1000;
    }

    /**
     * Converts RGBA to the encoder's YUV planes using BT.601, the same matrix the
     * camera used on the way in. Chroma is sampled once per 2x2 block.
     */
    private void fillYuv(Image image, byte[] rgba) {
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yb = planes[0].getBuffer();
        ByteBuffer ub = planes[1].getBuffer();
        ByteBuffer vb = planes[2].getBuffer();
        int yStride = planes[0].getRowStride();
        int uStride = planes[1].getRowStride();
        int vStride = planes[2].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vPix = planes[2].getPixelStride();

        for (int y = 0; y < height; y++) {
            int rowBase = y * width * 4;
            int yRow = y * yStride;
            boolean chromaRow = (y & 1) == 0;
            int cRow = (y >> 1);

            for (int x = 0; x < width; x++) {
                int p = rowBase + x * 4;
                int r = rgba[p] & 0xFF;
                int g = rgba[p + 1] & 0xFF;
                int b = rgba[p + 2] & 0xFF;

                int luma = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                yb.put(yRow + x, (byte) clamp(luma));

                if (chromaRow && (x & 1) == 0) {
                    int cb = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int cr = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    int cx = x >> 1;
                    ub.put(cRow * uStride + cx * uPix, (byte) clamp(cb));
                    vb.put(cRow * vStride + cx * vPix, (byte) clamp(cr));
                }
            }
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** Finishes the file and publishes it. Returns the saved item, or null on failure. */
    synchronized Uri stop() {
        if (encoder == null) {
            return null;
        }
        finished = true;
        running = false;
        if (writer != null) {
            try {
                writer.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            writer = null;
        }
        pending = null;
        pool = null;
        Uri saved = null;
        try {
            int index = encoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US);
            if (index >= 0) {
                encoder.queueInputBuffer(index, 0, 0, ptsUs(),
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
            drain(true);
        } catch (Exception e) {
            Log.w(TAG, "recorder: could not flush", e);
        }
        try {
            encoder.stop();
        } catch (Exception ignored) {
        }
        try {
            encoder.release();
        } catch (Exception ignored) {
        }
        try {
            if (muxer != null) {
                if (muxing) {
                    muxer.stop();
                }
                muxer.release();
            }
        } catch (Exception e) {
            Log.w(TAG, "recorder: muxer would not close", e);
        }
        try {
            if (descriptor != null) {
                descriptor.close();
            }
        } catch (Exception ignored) {
        }

        if (target != null && resolver != null) {
            try {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                resolver.update(target, done, null, null);
                saved = framesWritten > 0 ? target : null;
                if (framesWritten == 0) {
                    resolver.delete(target, null, null);
                }
            } catch (Exception e) {
                Log.w(TAG, "recorder: could not publish", e);
            }
        }

        Log.i(TAG, "recorder: stopped, " + framesWritten + " frames -> "
                + samplesWritten + " samples");
        encoder = null;
        muxer = null;
        descriptor = null;
        target = null;
        resolver = null;
        trackIndex = -1;
        muxing = false;
        return saved;
    }

    /** Moves whatever the encoder has produced into the muxer. */
    private void drain(boolean endOfStream) {
        while (true) {
            int status = encoder.dequeueOutputBuffer(bufferInfo,
                    endOfStream ? DEQUEUE_TIMEOUT_US : 0);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return; // nothing ready; on end-of-stream the flag below stops us
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxing && muxer != null) {
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxing = true;
                    Log.i(TAG, "recorder: muxer started, track " + trackIndex);
                }
            } else if (status >= 0) {
                ByteBuffer data = encoder.getOutputBuffer(status);
                boolean config =
                        (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (data != null && muxing && !config && bufferInfo.size > 0) {
                    muxer.writeSampleData(trackIndex, data, bufferInfo);
                    samplesWritten++;
                }
                encoder.releaseOutputBuffer(status, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            }
        }
    }
}
