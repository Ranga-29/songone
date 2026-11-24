package org.songsync.mobile;

public final class DeviceCalibrationTest {
    public static void main(String[] args) {
        testOutlierAndConfidenceGating();
        testRouteIsolationAndPersistence();
        System.out.println("DeviceCalibration profile learning, outlier filtering, and route isolation passed.");
    }

    private static void testOutlierAndConfidenceGating() {
        DeviceCalibration.Profile bt = new DeviceCalibration.Profile(
            "bt|48000|true|Normal", "bluetooth_a2dp",
            DeviceCalibration.OutputDeviceType.BLUETOOTH_A2DP, "Normal");

        // Unverified or low-confidence measurements must NEVER be ingested.
        if (bt.recordMeasurement(180.0, false, 0.90, 0.95, true, 1000L)
            || bt.recordMeasurement(180.0, true, 0.25, 0.95, true, 1001L)
            || bt.recordMeasurement(180.0, true, 0.85, 0.40, true, 1002L)) {
            throw new AssertionError("Calibration must ignore unverified or low-confidence sync.");
        }

        // First 2 measurements: below MIN_SAMPLES (3), so activeOffsetMs must stay 0.
        bt.recordMeasurement(195.0, true, 0.85, 0.95, true, 2000L);
        bt.recordMeasurement(202.0, true, 0.88, 0.95, true, 3000L);
        if (bt.activeOffsetMs() != 0) {
            throw new AssertionError("Must not apply offset before minimum sample count.");
        }

        // 3rd consistent verified measurement -> usable ~ 198 ms.
        bt.recordMeasurement(198.0, true, 0.90, 0.95, true, 4000L);
        if (!bt.isUsable() || Math.abs(bt.activeOffsetMs() - 198) > 3) {
            throw new AssertionError("Expected usable learned BT offset ~198ms, got " + bt.activeOffsetMs());
        }

        // Sudden network outlier (+310ms) must be rejected cleanly by MAD gate.
        if (bt.recordMeasurement(310.0, true, 0.90, 0.95, true, 5000L)) {
            throw new AssertionError("MAD gate should reject sudden 310ms outlier.");
        }
    }

    private static void testRouteIsolationAndPersistence() {
        DeviceCalibration.Manager mgr = new DeviceCalibration.Manager();
        DeviceCalibration.Profile bt = mgr.getOrCreate("bluetooth_a2dp", 48000, true, "Normal");
        for (int i = 0; i < 4; i++) {
            bt.recordMeasurement(210.0 + i, true, 0.9, 0.95, true, 1000L + i);
        }
        DeviceCalibration.Profile spk = mgr.getOrCreate("built_in_speaker", 48000, true, "Normal");
        if (spk.activeOffsetMs() != 0) {
            throw new AssertionError("Bluetooth latency must never leak onto built-in speaker.");
        }

        String serialized = mgr.toJsonString();
        DeviceCalibration.Manager reloaded = new DeviceCalibration.Manager();
        reloaded.loadJsonString(serialized);
        DeviceCalibration.Profile btReloaded = reloaded.getOrCreate("bluetooth_a2dp", 48000, true, "Normal");
        if (!btReloaded.isUsable() || btReloaded.activeOffsetMs() < 205) {
            throw new AssertionError("Reloaded BT profile lost learned calibration.");
        }
        reloaded.resetRoute("bluetooth_a2dp");
        if (btReloaded.isUsable() || btReloaded.activeOffsetMs() != 0) {
            throw new AssertionError("Reset must clear learned calibration.");
        }
        if (btReloaded.effectiveOffsetMs() != DeviceCalibration.OutputDeviceType.BLUETOOTH_A2DP.defaultOffsetMs) {
            throw new AssertionError("Uncalibrated BT profile should fall back to default headphone offset.");
        }
        DeviceCalibration.Profile wired = reloaded.getOrCreate("wired_headphones", 48000, true, "Normal");
        if (wired.effectiveOffsetMs() != DeviceCalibration.OutputDeviceType.WIRED_HEADPHONES.defaultOffsetMs) {
            throw new AssertionError("Uncalibrated wired headphones should fall back to default offset.");
        }
    }
}
