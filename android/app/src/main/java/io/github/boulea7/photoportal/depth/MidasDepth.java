package io.github.boulea7.photoportal.depth;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.graphics.Bitmap;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class MidasDepth {
    static final String MODEL = "midas_small_256_fp16.tflite";
    static final String REVISION = "60029dd423757afaed8f7a38fb4042b105ca1f6e";
    static final String SHA256 = "bec9bce704789e504ec306196fcb0aabe90fd25c2b9d7db382339741950890ca";
    private static final int MODEL_BYTES = 33_507_904;
    private static final int SIDE = 256;
    private static final float[] RED = channelTable(.485f, .229f);
    private static final float[] GREEN = channelTable(.456f, .224f);
    private static final float[] BLUE = channelTable(.406f, .225f);
    private static MappedByteBuffer verified;
    private static final ScheduledThreadPoolExecutor WATCHDOG = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "MiDaS cancellation");
        thread.setDaemon(true);
        return thread;
    });
    static {
        WATCHDOG.setRemoveOnCancelPolicy(true);
        WATCHDOG.setKeepAliveTime(5, TimeUnit.SECONDS);
        WATCHDOG.allowCoreThreadTimeOut(true);
    }

    static final class Prediction {
        final float[] inverse;
        final int[] guide;
        final int side;
        final String backend;

        Prediction(float[] inverse, int[] guide, int side, String backend) {
            this.inverse = inverse;
            this.guide = guide;
            this.side = side;
            this.backend = backend;
        }
    }

    private static synchronized MappedByteBuffer model(AssetManager assets) throws IOException {
        if (verified != null) return verified;
        try (AssetFileDescriptor asset = assets.openFd(MODEL); FileInputStream input = asset.createInputStream()) {
            if (asset.getDeclaredLength() != MODEL_BYTES) throw new IOException("engine_unavailable");
            MappedByteBuffer mapped = input.getChannel().map(FileChannel.MapMode.READ_ONLY,
                    asset.getStartOffset(), asset.getDeclaredLength());
            MessageDigest digest = DeviceDepth.digest();
            digest.update(mapped.asReadOnlyBuffer());
            if (!SHA256.equals(DeviceDepth.hex(digest.digest()))) throw new IOException("engine_unavailable");
            mapped.order(ByteOrder.nativeOrder());
            verified = mapped;
            return verified;
        }
    }

    private static float[] channelTable(float mean, float deviation) {
        float[] values = new float[256];
        for (int i = 0; i < values.length; i++) values[i] = (i / 255f - mean) / deviation;
        return values;
    }

    static Prediction infer(AssetManager assets, Bitmap photo, DeviceDepth.Job job) throws IOException {
        MappedByteBuffer model = model(assets);
        int[] guide = DeviceDepth.readPixels(photo, SIDE, SIDE);
        ByteBuffer input = ByteBuffer.allocateDirect(guide.length * 3 * 4).order(ByteOrder.nativeOrder());
        FloatBuffer floats = input.asFloatBuffer();
        for (int pixel : guide) {
            floats.put(RED[(pixel >> 16) & 255]);
            floats.put(GREEN[(pixel >> 8) & 255]);
            floats.put(BLUE[pixel & 255]);
        }
        job.check();
        // Some CPU drivers reject a delegated FP16 node on allocation or first dispatch.
        // The reference CPU path executes the same graph and weights.
        try {
            return run(model, input, guide, true, job);
        } catch (RuntimeException | LinkageError delegatedFailure) {
            job.check();
            try {
                return run(model, input, guide, false, job);
            } catch (RuntimeException | LinkageError referenceFailure) {
                job.check();
                IOException error = new IOException("engine_unavailable", referenceFailure);
                error.addSuppressed(delegatedFailure);
                throw error;
            }
        }
    }

    private static Prediction run(MappedByteBuffer model, ByteBuffer input, int[] guide,
                                  boolean xnnpack, DeviceDepth.Job job) throws IOException {
        Interpreter.Options options = new Interpreter.Options().setNumThreads(2)
                .setUseXNNPACK(xnnpack).setCancellable(true);
        try (Interpreter runner = new Interpreter(model, options)) {
            runner.allocateTensors();
            if (runner.getInputTensor(0).dataType() != DataType.FLOAT32
                    || runner.getOutputTensor(0).dataType() != DataType.FLOAT32
                    || !Arrays.equals(runner.getInputTensor(0).shape(), new int[]{1, SIDE, SIDE, 3})
                    || !Arrays.equals(runner.getOutputTensor(0).shape(), new int[]{1, SIDE, SIDE})) {
                throw new IOException("engine_unavailable");
            }
            ByteBuffer output = ByteBuffer.allocateDirect(SIDE * SIDE * 4).order(ByteOrder.nativeOrder());
            input.rewind();
            job.check();
            callCancellable(runner, input, output, job);
            job.check();
            float[] inverse = new float[SIDE * SIDE];
            output.rewind();
            output.asFloatBuffer().get(inverse);
            return new Prediction(inverse, guide, SIDE, xnnpack ? "cpu-xnnpack" : "cpu-reference");
        }
    }

    private static void callCancellable(Interpreter runner, ByteBuffer input, ByteBuffer output,
                                        DeviceDepth.Job job) {
        // setCancelled is the interpreter's cross-thread API. Guard its lifetime against close().
        boolean[] active = {true};
        ScheduledFuture<?> watch = WATCHDOG.scheduleWithFixedDelay(() -> {
            synchronized (active) {
                if (active[0] && job.stopped()) runner.setCancelled(true);
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        try {
            runner.run(input, output);
        } finally {
            synchronized (active) {
                active[0] = false;
            }
            watch.cancel(false);
        }
    }
}
