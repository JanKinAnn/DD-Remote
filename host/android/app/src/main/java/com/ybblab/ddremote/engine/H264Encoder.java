// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Low-latency scrcpy-style H.264 encoder reading directly from a Surface.
 * Emits Annex-B NAL units with SPS/PPS prepended to keyframes and computes the exact avc1.PPCCLL codec string.
 */
final class H264Encoder implements AutoCloseable {
    private static final String TAG = "RemoteH264Encoder";
    static final int FLAG_KEY_FRAME = 1;

    interface PacketListener {
        void onConfig(String codecString, int width, int height);
        void onPacket(long ptsUs, int flags, byte[] annexB);
        default void onError(Throwable error) {}
    }

    private final int width;
    private final int height;
    private final PacketListener listener;
    private final MediaCodec codec;
    private final Surface inputSurface;
    private final Thread drainThread;
    private volatile boolean running = true;
    private volatile byte[] codecConfig;
    private volatile String codecString = "avc1.42E033";

    /** Aligns dimensions to the hardware AVC encoder's supported alignment and range (critical for foldables). */
    static int[] alignDimensions(int w, int h) {
        int outW = Math.max(16, w & ~1);
        int outH = Math.max(16, h & ~1);
        MediaCodec probe = null;
        try {
            probe = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaCodecInfo.CodecCapabilities caps = probe.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaCodecInfo.VideoCapabilities vc = caps != null ? caps.getVideoCapabilities() : null;
            if (vc != null) {
                int maxW = vc.getSupportedWidths().getUpper();
                int maxH = vc.getSupportedHeights().getUpper();
                int minW = vc.getSupportedWidths().getLower();
                int minH = vc.getSupportedHeights().getLower();
                double scale = 1.0;
                if (outW > maxW) scale = Math.min(scale, maxW / (double) outW);
                if (outH > maxH) scale = Math.min(scale, maxH / (double) outH);
                if (scale < 1.0) {
                    outW = (int) Math.floor(outW * scale);
                    outH = (int) Math.floor(outH * scale);
                }
                int wAlign = Math.max(2, vc.getWidthAlignment());
                int hAlign = Math.max(2, vc.getHeightAlignment());
                outW = Math.max(minW, (outW / wAlign) * wAlign);
                outH = Math.max(minH, (outH / hAlign) * hAlign);
                if (!vc.isSizeSupported(outW, outH)) {
                    // Check height constraint for this width (critical on portrait/foldable macroblock-capped encoders).
                    try {
                        Range<Integer> heightsForW = vc.getSupportedHeightsFor(outW);
                        if (heightsForW != null && outH > heightsForW.getUpper()) {
                            double hScale = heightsForW.getUpper() / (double) outH;
                            outW = Math.max(minW, ((int) Math.floor(outW * hScale) / wAlign) * wAlign);
                            outH = Math.max(minH, (heightsForW.getUpper() / hAlign) * hAlign);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                int stepAlignW = Math.max(16, wAlign);
                int stepAlignH = Math.max(16, hAlign);
                for (int attempt = 0; attempt < 8 && !vc.isSizeSupported(outW, outH); attempt++) {
                    if (attempt == 0) {
                        outW = Math.max(minW, (outW / stepAlignW) * stepAlignW);
                        outH = Math.max(minH, (outH / stepAlignH) * stepAlignH);
                    } else {
                        outW = Math.max(minW, ((int) Math.floor(outW * 0.85) / stepAlignW) * stepAlignW);
                        outH = Math.max(minH, ((int) Math.floor(outH * 0.85) / stepAlignH) * stepAlignH);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (probe != null) {
                try { probe.release(); } catch (Throwable ignored) {}
            }
        }
        return new int[]{Math.max(16, outW & ~1), Math.max(16, outH & ~1)};
    }

    H264Encoder(int width, int height, int bitRate, int fps, PacketListener listener) throws Exception {
        this.width = width;
        this.height = height;
        this.listener = listener;
        MediaCodec created = null;
        Surface surface = null;
        Exception lastError = null;
        for (String name : candidateEncoders()) {
            MediaCodec candidate = null;
            Surface candidateSurface = null;
            try {
                candidate = name == null
                        ? MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        : MediaCodec.createByCodecName(name);
                configureWithFallbacks(candidate, width, height, bitRate, fps);
                candidateSurface = candidate.createInputSurface();
                candidate.start();
                created = candidate;
                surface = candidateSurface;
                break;
            } catch (Exception error) {
                lastError = error;
                if (candidateSurface != null) {
                    try { candidateSurface.release(); } catch (Throwable ignored) {}
                }
                if (candidate != null) {
                    try { candidate.release(); } catch (Throwable ignored) {}
                }
            }
        }
        if (created == null || surface == null) {
            throw lastError != null ? lastError : new IllegalStateException("No AVC encoder available");
        }
        this.codec = created;
        this.inputSurface = surface;
        this.drainThread = new Thread(this::drainLoop, "remote-h264-drain");
        this.drainThread.setDaemon(true);
        this.drainThread.start();
    }

    /** Primary system AVC encoder first, followed by any alternate hardware/software AVC encoders. */
    private static List<String> candidateEncoders() {
        List<String> names = new ArrayList<>();
        names.add(null);
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                        names.add(info.getName());
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return names;
    }

    private static int bestBaselineLevel(MediaCodec encoder) {
        int best = 0;
        try {
            MediaCodecInfo.CodecCapabilities caps = encoder.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            if (caps != null && caps.profileLevels != null) {
                for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                            && pl.level <= MediaCodecInfo.CodecProfileLevel.AVCLevel51
                            && pl.level > best) {
                        best = pl.level;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    private static void configureWithFallbacks(MediaCodec encoder, int width, int height, int bitRate, int fps) {
        try {
            configureEncoder(encoder, width, height, bitRate, fps, true, true);
            return;
        } catch (Exception ignored) {
            encoder.reset();
        }
        try {
            // Keep Baseline + no B-frames while dropping optional vendor-sensitive keys (LOW_LATENCY/CBR/PRIORITY).
            configureEncoder(encoder, width, height, bitRate, fps, true, false);
            return;
        } catch (Exception ignored) {
            encoder.reset();
        }
        try {
            configureEncoder(encoder, width, height, bitRate, fps, false, false);
            return;
        } catch (Exception ignored) {
            encoder.reset();
        }
        MediaFormat bare = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        bare.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        bare.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        bare.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        bare.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
        encoder.configure(bare, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private static void configureEncoder(
            MediaCodec encoder, int width, int height, int bitRate, int fps,
            boolean baselineProfile, boolean lowLatencyExtras) {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        if (baselineProfile) {
            int level = bestBaselineLevel(encoder);
            if (level > 0) {
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                format.setInteger(MediaFormat.KEY_LEVEL, level);
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }
        if (lowLatencyExtras) {
            if (Build.VERSION.SDK_INT >= 30) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            // Constant bitrate keeps each frame's size predictable, which keeps the send queue short.
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            // Real-time priority, and a repeated frame while the picture is still.
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            // Requested sync frames keep recovery fast; a longer periodic interval avoids a large keyframe spike every second.
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
        } else {
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
        }
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    Surface getInputSurface() {
        return inputSurface;
    }

    String getCodecString() {
        return codecString;
    }

    /** Changes the target bitrate while running. */
    void setBitRate(int bitRate) {
        if (!running) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitRate);
            codec.setParameters(params);
        } catch (Throwable ignored) {
        }
    }

    void requestSyncFrame() {
        if (!running) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(params);
        } catch (Throwable ignored) {
        }
    }

    private void publishConfig(byte[] rawConfig) {
        if (rawConfig == null || rawConfig.length == 0) return;
        byte[] patchedConfig = H264SpsPatcher.patchAnnexB(rawConfig);
        codecConfig = patchedConfig;
        codecString = parseAvcCodecString(patchedConfig);
        listener.onConfig(codecString, width, height);
    }

    private void extractFormatCsd(MediaFormat format) {
        if (format == null) return;
        ByteBuffer csd0 = format.getByteBuffer("csd-0");
        ByteBuffer csd1 = format.getByteBuffer("csd-1");
        if (csd0 == null || !csd0.hasRemaining()) return;
        ByteBuffer d0 = csd0.duplicate();
        int len0 = d0.remaining();
        ByteBuffer d1 = csd1 != null ? csd1.duplicate() : null;
        int len1 = d1 != null ? d1.remaining() : 0;
        byte[] combined = new byte[len0 + len1];
        d0.get(combined, 0, len0);
        if (d1 != null && len1 > 0) d1.get(combined, len0, len1);
        publishConfig(combined);
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int index = codec.dequeueOutputBuffer(info, 25_000L);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (codecConfig == null) extractFormatCsd(codec.getOutputFormat());
                    continue;
                }
                if (index < 0) continue;
                try {
                    ByteBuffer out = codec.getOutputBuffer(index);
                    if (out != null && info.size > 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        byte[] bytes = new byte[info.size];
                        out.get(bytes);
                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (isConfig) {
                            publishConfig(bytes);
                        }
                        if (!isConfig || keyFrame) {
                            byte[] payload = keyFrame ? H264SpsPatcher.patchAnnexB(bytes) : bytes;
                            if (keyFrame && codecConfig != null && !startsWithSps(payload)) {
                                byte[] combined = new byte[codecConfig.length + payload.length];
                                System.arraycopy(codecConfig, 0, combined, 0, codecConfig.length);
                                System.arraycopy(payload, 0, combined, codecConfig.length, payload.length);
                                payload = combined;
                            }
                            listener.onPacket(info.presentationTimeUs, keyFrame ? FLAG_KEY_FRAME : 0, payload);
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            } catch (Throwable error) {
                boolean unexpected = running;
                running = false;
                if (unexpected) {
                    Log.w(TAG, "drainLoop stopped", error);
                    try { listener.onError(error); } catch (Throwable ignored) {}
                }
                break;
            }
        }
    }

    private static boolean startsWithSps(byte[] nal) {
        if (nal.length >= 5 && nal[0] == 0 && nal[1] == 0 && nal[2] == 0 && nal[3] == 1) {
            return (nal[4] & 0x1F) == 7;
        }
        if (nal.length >= 4 && nal[0] == 0 && nal[1] == 0 && nal[2] == 1) {
            return (nal[3] & 0x1F) == 7;
        }
        return false;
    }

    private static String parseAvcCodecString(byte[] config) {
        for (int i = 0; i + 7 < config.length; i++) {
            if (config[i] == 0 && config[i + 1] == 0 && config[i + 2] == 0 && config[i + 3] == 1 && (config[i + 4] & 0x1F) == 7) {
                return String.format(Locale.ROOT, "avc1.%02X%02X%02X", config[i + 5] & 0xFF, config[i + 6] & 0xFF, config[i + 7] & 0xFF);
            }
            if (config[i] == 0 && config[i + 1] == 0 && config[i + 2] == 1 && (config[i + 3] & 0x1F) == 7 && i + 6 < config.length) {
                return String.format(Locale.ROOT, "avc1.%02X%02X%02X", config[i + 4] & 0xFF, config[i + 5] & 0xFF, config[i + 6] & 0xFF);
            }
        }
        return "avc1.42E033";
    }

    @Override
    public void close() {
        boolean wasRunning = running;
        running = false;
        if (wasRunning) {
            try { codec.signalEndOfInputStream(); } catch (Throwable ignored) {}
        }
        if (Thread.currentThread() != drainThread) {
            try { drainThread.join(1000L); } catch (InterruptedException ignored) {}
        }
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
        try { inputSurface.release(); } catch (Throwable ignored) {}
    }
}
