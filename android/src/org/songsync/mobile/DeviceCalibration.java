package org.songsync.mobile;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Conservative, route-scoped device latency learning and profile storage.
 * Never learns from unverified/uncertain sync or applies Bluetooth corrections to speakers.
 */
final class DeviceCalibration {
    enum OutputDeviceType {
        BUILT_IN_SPEAKER("built_in_speaker", "Built-in speaker", 0),
        WIRED_HEADPHONES("wired_headphones", "Wired headphones", 20),
        BLUETOOTH_A2DP("bluetooth_a2dp", "Bluetooth audio", 50),
        USB_AUDIO("usb_audio", "USB audio", 20),
        EXTERNAL_SPEAKER("external_speaker", "External speaker", 0),
        UNKNOWN("unknown", "Unknown output", 0);

        final String id;
        final String displayName;
        final int defaultOffsetMs;

        OutputDeviceType(String id, String displayName, int defaultOffsetMs) {
            this.id = id;
            this.displayName = displayName;
            this.defaultOffsetMs = defaultOffsetMs;
        }

        static OutputDeviceType fromRouteLabel(String routeLabel) {
            if (routeLabel == null || routeLabel.isEmpty()) return UNKNOWN;
            if ("built_in_speaker".equals(routeLabel) || "built_in_earpiece".equals(routeLabel)) {
                return BUILT_IN_SPEAKER;
            }
            if ("wired_headphones".equals(routeLabel) || "wired_headset".equals(routeLabel)) {
                return WIRED_HEADPHONES;
            }
            if ("bluetooth_a2dp".equals(routeLabel) || "bluetooth_sco".equals(routeLabel)
                || "ble_audio".equals(routeLabel)) {
                return BLUETOOTH_A2DP;
            }
            if ("usb_audio".equals(routeLabel)) return USB_AUDIO;
            return EXTERNAL_SPEAKER;
        }
    }

    static final class Profile {
        static final int MIN_SAMPLES = 3;
        static final double MIN_CONFIDENCE = 0.70;
        static final int MAX_SAMPLES = 12;

        final String key;
        final String routeLabel;
        final OutputDeviceType deviceType;
        final String audioMode;
        double learnedOffsetMs;
        double confidence;
        int measurementCount;
        long lastCalibratedAtMs;
        final double[] samples = new double[MAX_SAMPLES];

        Profile(String key, String routeLabel, OutputDeviceType deviceType, String audioMode) {
            this.key = key;
            this.routeLabel = routeLabel;
            this.deviceType = deviceType;
            this.audioMode = audioMode;
        }

        boolean isUsable() {
            return measurementCount >= MIN_SAMPLES && confidence >= MIN_CONFIDENCE;
        }

        int activeOffsetMs() {
            return isUsable() ? (int) Math.round(learnedOffsetMs) : 0;
        }

        int effectiveOffsetMs() {
            return isUsable() ? (int) Math.round(learnedOffsetMs) : deviceType.defaultOffsetMs;
        }

        boolean recordMeasurement(
            double observedOffsetMs,
            boolean syncVerified,
            double alignmentConfidence,
            double idConfidence,
            boolean signalUsable,
            long nowMs
        ) {
            if (!syncVerified || !signalUsable || alignmentConfidence < 0.45 || idConfidence < 0.65
                || !Double.isFinite(observedOffsetMs) || Math.abs(observedOffsetMs) > 350.0) {
                return false;
            }
            if (measurementCount >= 3) {
                double med = median(samples, measurementCount);
                double[] devs = new double[measurementCount];
                for (int i = 0; i < measurementCount; i++) devs[i] = Math.abs(samples[i] - med);
                double mad = Math.max(8.0, median(devs, measurementCount));
                if (Math.abs(observedOffsetMs - med) > 3.5 * mad
                    && Math.abs(observedOffsetMs - med) > 35.0) {
                    return false;
                }
            }
            if (measurementCount < MAX_SAMPLES) {
                samples[measurementCount++] = observedOffsetMs;
            } else {
                System.arraycopy(samples, 1, samples, 0, MAX_SAMPLES - 1);
                samples[MAX_SAMPLES - 1] = observedOffsetMs;
            }
            double med = median(samples, measurementCount);
            double min = samples[0];
            double max = samples[0];
            for (int i = 1; i < measurementCount; i++) {
                if (samples[i] < min) min = samples[i];
                if (samples[i] > max) max = samples[i];
            }
            double countScore = Math.min(1.0, measurementCount / 4.0);
            double spreadScore = Math.max(0.0, 1.0 - (max - min) / 80.0);
            confidence = Math.round((0.55 * countScore + 0.45 * spreadScore) * 1000.0) / 1000.0;
            learnedOffsetMs = Math.max(-250.0, Math.min(450.0, Math.round(med * 100.0) / 100.0));
            lastCalibratedAtMs = nowMs;
            return true;
        }

        void reset() {
            measurementCount = 0;
            learnedOffsetMs = 0.0;
            confidence = 0.0;
            lastCalibratedAtMs = 0L;
        }

        private static double median(double[] arr, int count) {
            double[] copy = Arrays.copyOf(arr, count);
            Arrays.sort(copy);
            int mid = count / 2;
            return (count % 2 == 1) ? copy[mid] : 0.5 * (copy[mid - 1] + copy[mid]);
        }
    }

    static final class Manager {
        private final Map<String, Profile> profiles = new HashMap<>();

        static String profileKey(String routeLabel, int outputRate, boolean lowLatency, String audioMode) {
            String r = (routeLabel == null || routeLabel.isEmpty()) ? "unknown" : routeLabel;
            String m = (audioMode == null || audioMode.isEmpty()) ? "Normal" : audioMode;
            return r + "|" + outputRate + "|" + lowLatency + "|" + m;
        }

        synchronized Profile getOrCreate(
            String routeLabel, int outputRate, boolean lowLatency, String audioMode
        ) {
            String k = profileKey(routeLabel, outputRate, lowLatency, audioMode);
            Profile p = profiles.get(k);
            if (p == null) {
                p = new Profile(k, routeLabel, OutputDeviceType.fromRouteLabel(routeLabel), audioMode);
                profiles.put(k, p);
            }
            return p;
        }

        synchronized void resetAll() {
            for (Profile p : profiles.values()) p.reset();
        }

        synchronized void resetRoute(String routeLabel) {
            if (routeLabel == null) return;
            for (Profile p : profiles.values()) {
                if (routeLabel.equals(p.routeLabel)) p.reset();
            }
        }

        synchronized String toJsonString() {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Profile> e : profiles.entrySet()) {
                Profile p = e.getValue();
                if (sb.length() > 0) sb.append('\n');
                sb.append(safeField(p.key)).append('\t')
                    .append(safeField(p.routeLabel)).append('\t')
                    .append(safeField(p.audioMode)).append('\t')
                    .append(String.format(Locale.ROOT, "%.3f\t%.4f\t%d\t",
                        p.learnedOffsetMs, p.confidence, p.lastCalibratedAtMs));
                for (int i = 0; i < p.measurementCount; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(String.format(Locale.ROOT, "%.3f", p.samples[i]));
                }
            }
            return sb.toString();
        }

        synchronized void loadJsonString(String raw) {
            profiles.clear();
            if (raw == null || raw.isEmpty()) return;
            for (String line : raw.split("\n")) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length < 7) continue;
                String k = parts[0];
                String route = parts[1];
                String mode = parts[2];
                Profile p = new Profile(k, route, OutputDeviceType.fromRouteLabel(route), mode);
                try {
                    p.learnedOffsetMs = Double.parseDouble(parts[3]);
                    p.confidence = Double.parseDouble(parts[4]);
                    p.lastCalibratedAtMs = Long.parseLong(parts[5]);
                    if (!parts[6].isEmpty()) {
                        String[] nums = parts[6].split(",");
                        p.measurementCount = Math.min(Profile.MAX_SAMPLES, nums.length);
                        for (int j = 0; j < p.measurementCount; j++) {
                            p.samples[j] = Double.parseDouble(nums[j]);
                        }
                    }
                    profiles.put(k, p);
                } catch (NumberFormatException ignored) {
                }
            }
        }

        private static String safeField(String val) {
            return val == null ? "" : val.replace('\t', ' ').replace('\n', ' ');
        }
    }

    private DeviceCalibration() { }
}
