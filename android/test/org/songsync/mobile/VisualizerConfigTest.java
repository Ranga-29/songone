package org.songsync.mobile;

public class VisualizerConfigTest {
    public static void main(String[] args) {
        VisualizerConfig def = VisualizerConfig.defaults();
        check(def.type == VisualizerConfig.Type.SPECTRUM, "Default type");
        check(def.source == VisualizerConfig.Source.PLAYBACK, "Default source");
        check(def.sensitivity == 1.0f, "Default sensitivity");
        check(def.smoothing == VisualizerConfig.Smoothing.MEDIUM, "Default smoothing");
        check(def.updateFps == 18 && def.frameDelayMs() == 56, "Default 18fps delay ~56ms");
        check(def.showOverArtwork, "Default showOverArtwork");

        // Clamping sensitivity & FPS sanitization.
        check(VisualizerConfig.clampSensitivity(0.1f) == 0.5f, "Lower bound 0.5x");
        check(VisualizerConfig.clampSensitivity(5.0f) == 2.0f, "Upper bound 2.0x");
        check(VisualizerConfig.clampSensitivity(Float.NaN) == 1.0f, "NaN falls back to 1.0");
        check(VisualizerConfig.sanitizeFps(60) == 30, "High FPS maps to 30");
        check(VisualizerConfig.sanitizeFps(17) == 18, "Mid FPS maps to 18");
        check(VisualizerConfig.sanitizeFps(5) == 10, "Low FPS maps to 10");

        // Safe parsing & fluent copy helpers.
        check(VisualizerConfig.parseType("bad") == VisualizerConfig.Type.SPECTRUM, "Bad type fallback");
        check(VisualizerConfig.parseSource("MIC") == VisualizerConfig.Source.MIC, "MIC source parses");
        check(VisualizerConfig.parseSmoothing("HIGH") == VisualizerConfig.Smoothing.HIGH, "HIGH smoothing parses");

        VisualizerConfig custom = def.withType(VisualizerConfig.Type.BASS_MID_TREBLE)
            .withSensitivity(1.5f)
            .withUpdateFps(30)
            .withShowOverArtwork(false);
        check(custom.type == VisualizerConfig.Type.BASS_MID_TREBLE
            && custom.sensitivity == 1.5f
            && custom.updateFps == 30
            && custom.frameDelayMs() == 33
            && !custom.showOverArtwork,
            "Fluent with* builders update fields accurately");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
