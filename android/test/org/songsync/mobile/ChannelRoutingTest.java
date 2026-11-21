package org.songsync.mobile;

public class ChannelRoutingTest {
    public static void main(String[] args) {
        check(ChannelRouting.fromPref(null) == ChannelRouting.Mode.STEREO, "null defaults to STEREO");
        check(ChannelRouting.fromPref("bogus") == ChannelRouting.Mode.STEREO, "unknown defaults to STEREO");
        check(ChannelRouting.fromPref("MONO_RIGHT") == ChannelRouting.Mode.MONO_RIGHT, "valid name parses");

        short[] buf = {1000, -2000, 300, -400};
        short[] stereo = buf.clone();
        ChannelRouting.applyToBuffer(stereo, 2, ChannelRouting.Mode.STEREO);
        check(stereo[0] == 1000 && stereo[1] == -2000 && stereo[2] == 300 && stereo[3] == -400, "STEREO preserves L/R");

        short[] leftOnly = buf.clone();
        ChannelRouting.applyToBuffer(leftOnly, 2, ChannelRouting.Mode.LEFT_ONLY);
        check(leftOnly[0] == 1000 && leftOnly[1] == 0 && leftOnly[2] == 300 && leftOnly[3] == 0, "LEFT_ONLY mutes R");

        short[] rightOnly = buf.clone();
        ChannelRouting.applyToBuffer(rightOnly, 2, ChannelRouting.Mode.RIGHT_ONLY);
        check(rightOnly[0] == 0 && rightOnly[1] == -2000 && rightOnly[2] == 0 && rightOnly[3] == -400, "RIGHT_ONLY mutes L");

        short[] monoLeft = buf.clone();
        ChannelRouting.applyToBuffer(monoLeft, 2, ChannelRouting.Mode.MONO_LEFT);
        check(monoLeft[0] == 1000 && monoLeft[1] == 1000 && monoLeft[2] == 300 && monoLeft[3] == 300, "MONO_LEFT duplicates L");

        short[] monoRight = buf.clone();
        ChannelRouting.applyToBuffer(monoRight, 2, ChannelRouting.Mode.MONO_RIGHT);
        check(monoRight[0] == -2000 && monoRight[1] == -2000 && monoRight[2] == -400 && monoRight[3] == -400, "MONO_RIGHT duplicates R");

        check(ChannelRouting.monoLeftGain(ChannelRouting.Mode.RIGHT_ONLY) == 0.0f
            && ChannelRouting.monoRightGain(ChannelRouting.Mode.RIGHT_ONLY) == 1.0f, "mono gain right-only");
        check(ChannelRouting.monoLeftGain(ChannelRouting.Mode.LEFT_ONLY) == 1.0f
            && ChannelRouting.monoRightGain(ChannelRouting.Mode.LEFT_ONLY) == 0.0f, "mono gain left-only");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
