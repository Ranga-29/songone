package org.songsync.mobile;

/**
 * Pure visualization configuration (type, signal source, sensitivity, smoothing, frame rate,
 * and over-artwork overlay) with safe clamping and preference serialization.
 */
final class VisualizerConfig {
    enum Type {
        SPECTRUM("Spectrum bars"),
        WAVEFORM("Waveform"),
        LEVEL_METER("Level meter"),
        BASS_MID_TREBLE("Bass · Mid · Treble"),
        OFF("Off");

        final String label;

        Type(String label) {
            this.label = label;
        }
    }

    enum Source {
        PLAYBACK("Playback output"),
        MIC("Microphone input");

        final String label;

        Source(String label) {
            this.label = label;
        }
    }

    enum Smoothing {
        LOW("Low (snappy)", 0.72f, 0.42f),
        MEDIUM("Medium (balanced)", 0.50f, 0.22f),
        HIGH("High (silky)", 0.28f, 0.11f);

        final String label;
        final float riseRate;
        final float fallRate;

        Smoothing(String label, float riseRate, float fallRate) {
            this.label = label;
            this.riseRate = riseRate;
            this.fallRate = fallRate;
        }
    }

    static final float MIN_SENSITIVITY = 0.5f;
    static final float MAX_SENSITIVITY = 2.0f;
    static final int[] VALID_FPS = {30, 18, 10};

    final Type type;
    final Source source;
    final float sensitivity;
    final Smoothing smoothing;
    final int updateFps;
    final boolean showOverArtwork;

    VisualizerConfig(
        Type type,
        Source source,
        float sensitivity,
        Smoothing smoothing,
        int updateFps,
        boolean showOverArtwork
    ) {
        this.type = type == null ? Type.SPECTRUM : type;
        this.source = source == null ? Source.PLAYBACK : source;
        this.sensitivity = clampSensitivity(sensitivity);
        this.smoothing = smoothing == null ? Smoothing.MEDIUM : smoothing;
        this.updateFps = sanitizeFps(updateFps);
        this.showOverArtwork = showOverArtwork;
    }

    static VisualizerConfig defaults() {
        return new VisualizerConfig(
            Type.SPECTRUM, Source.PLAYBACK, 1.0f, Smoothing.MEDIUM, 18, true);
    }

    static float clampSensitivity(float value) {
        if (!Float.isFinite(value)) return 1.0f;
        return Math.max(MIN_SENSITIVITY, Math.min(MAX_SENSITIVITY, value));
    }

    static int sanitizeFps(int fps) {
        if (fps >= 24) return 30;
        if (fps <= 13) return 10;
        return 18;
    }

    int frameDelayMs() {
        return Math.max(33, Math.round(1000.0f / sanitizeFps(updateFps)));
    }

    static Type parseType(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Type.SPECTRUM;
        try {
            return Type.valueOf(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return Type.SPECTRUM;
        }
    }

    static Source parseSource(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Source.PLAYBACK;
        try {
            return Source.valueOf(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return Source.PLAYBACK;
        }
    }

    static Smoothing parseSmoothing(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Smoothing.MEDIUM;
        try {
            return Smoothing.valueOf(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return Smoothing.MEDIUM;
        }
    }

    VisualizerConfig withType(Type next) {
        return new VisualizerConfig(next, source, sensitivity, smoothing, updateFps, showOverArtwork);
    }

    VisualizerConfig withSource(Source next) {
        return new VisualizerConfig(type, next, sensitivity, smoothing, updateFps, showOverArtwork);
    }

    VisualizerConfig withSensitivity(float next) {
        return new VisualizerConfig(type, source, next, smoothing, updateFps, showOverArtwork);
    }

    VisualizerConfig withSmoothing(Smoothing next) {
        return new VisualizerConfig(type, source, sensitivity, next, updateFps, showOverArtwork);
    }

    VisualizerConfig withUpdateFps(int next) {
        return new VisualizerConfig(type, source, sensitivity, smoothing, next, showOverArtwork);
    }

    VisualizerConfig withShowOverArtwork(boolean next) {
        return new VisualizerConfig(type, source, sensitivity, smoothing, updateFps, next);
    }
}
