package org.songsync.mobile;

/**
 * Pure audio output channel routing transforms (Stereo, Left-only, Right-only, Mono L/R).
 */
final class ChannelRouting {
    enum Mode {
        STEREO("Stereo (L/R)"),
        LEFT_ONLY("Left channel only"),
        RIGHT_ONLY("Right channel only"),
        MONO_LEFT("Mono (Left -> Both)"),
        MONO_RIGHT("Mono (Right -> Both)");

        final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    static Mode fromPref(String value) {
        if (value == null || value.trim().isEmpty()) return Mode.STEREO;
        try {
            return Mode.valueOf(value.trim());
        } catch (IllegalArgumentException ignored) {
            return Mode.STEREO;
        }
    }

    static void applyToBuffer(short[] interleavedStereo, int frames, Mode mode) {
        if (interleavedStereo == null || frames <= 0 || mode == null || mode == Mode.STEREO) {
            return;
        }
        int limit = Math.min(frames, interleavedStereo.length / 2);
        switch (mode) {
            case LEFT_ONLY:
                for (int f = 0; f < limit; f++) {
                    interleavedStereo[f * 2 + 1] = 0;
                }
                break;
            case RIGHT_ONLY:
                for (int f = 0; f < limit; f++) {
                    interleavedStereo[f * 2] = 0;
                }
                break;
            case MONO_LEFT:
                for (int f = 0; f < limit; f++) {
                    interleavedStereo[f * 2 + 1] = interleavedStereo[f * 2];
                }
                break;
            case MONO_RIGHT:
                for (int f = 0; f < limit; f++) {
                    interleavedStereo[f * 2] = interleavedStereo[f * 2 + 1];
                }
                break;
            default:
                break;
        }
    }

    static float monoLeftGain(Mode mode) {
        return mode == Mode.RIGHT_ONLY ? 0.0f : 1.0f;
    }

    static float monoRightGain(Mode mode) {
        return mode == Mode.LEFT_ONLY ? 0.0f : 1.0f;
    }

    private ChannelRouting() { }
}
