"""v16 tests & benchmarks: fades/de-click, Mawwa/Nagada downloads, HQ, EQ, vocal feasibility, & cal."""

from __future__ import annotations

import importlib.util
import sys
import time
import types
from pathlib import Path

import numpy as np

from songsync import device_profile, download_manager, effects


def _load_android_downloader():
    if "yt_dlp" not in sys.modules:
        yt_dlp = types.ModuleType("yt_dlp")
        yt_dlp.YoutubeDL = object
        utils = types.ModuleType("yt_dlp.utils")
        utils.DownloadError = RuntimeError
        utils.match_filter_func = lambda _expr: lambda _info, incomplete=False: None
        sys.modules["yt_dlp"] = yt_dlp
        sys.modules["yt_dlp.utils"] = utils
    path = Path(__file__).resolve().parents[1] / "android" / "embedded_downloader.py"
    spec = importlib.util.spec_from_file_location("android_embedded_downloader_v16", path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules["android_embedded_downloader_v16"] = mod
    assert spec and spec.loader
    spec.loader.exec_module(mod)
    return mod


def test_fade_envelope_eliminates_clicks_and_preserves_timing() -> None:
    rate = 48000
    t = np.arange(rate, dtype=np.float32) / rate
    raw = np.column_stack(
        [0.85 * np.cos(2 * np.pi * 440.0 * t), 0.85 * np.cos(2 * np.pi * 440.0 * t)]
    ).astype(np.float32)

    # Without fade: first boundary jump is 0 -> 0.85
    unsmoothed_jump = float(np.max(np.abs(raw[0])))
    assert unsmoothed_jump > 0.80

    fade = effects.FadeEnvelope(rate, fade_in_ms=180.0, fade_out_ms=120.0)
    processed = np.zeros_like(raw)
    block = 480
    for start in range(0, len(raw), block):
        chunk = raw[start : start + block].copy()
        processed[start : start + block] = fade.process_block(chunk)
        if start == block * 25:
            fade.start_fade_out()
    assert abs(float(processed[0, 0])) < 0.01
    peak_step = effects.measure_block_discontinuity(processed[: block * 2])
    assert peak_step < 0.06
    print(f"V16_BENCHMARK fade_start_sample={abs(processed[0, 0]):.5f} peak_step={peak_step:.4f}")


def test_mawwa_enthaina_label_channel_and_format_fix_plus_validation(tmp_path: Path) -> None:
    """Mawwa Enthaina: label-channel uploads & unknown-filesize progressive formats download reliably."""
    ed = _load_android_downloader()
    # Regression condition: YouTube title uses film/actor rather than Shazam's vocalist, uploaded on label channel.
    entries = [
        {
            "id": "label111111",
            "title": "Mawa Enthaina Full Audio Song | Guntur Kaaram | Mahesh Babu | Thaman S",
            "channel": "Aditya Music",
            "channel_is_verified": True,
            "duration": 212,
        },
        {
            "id": "cover222222",
            "title": "Mawwa Enthaina Cover Version",
            "channel": "Home Studio",
            "duration": 200,
        },
    ]
    ranked = ed.ranked_videos('Mawwa Enthaina (From "Guntur Kaaram")', "Sri Krishna", entries)
    assert ranked == ["https://www.youtube.com/watch?v=label111111"]
    assert "[filesize<=?48M]" in ed.PLAYABLE
    assert "[protocol!*=m3u8][protocol!*=dash]" in ed.PLAYABLE
    assert (
        ed.options(tmp_path, tmp_path / "qjs", lambda _: None)["concurrent_fragment_downloads"] == 1
    )

    # Corrupt HTML error page saved with .audio extension must fail integrity check cleanly.
    bad = tmp_path / "bad.audio"
    bad.write_bytes(b"<!DOCTYPE html><html>403 Forbidden</html>" + b" " * 5000)
    bad_rep = download_manager.validate_downloaded_file(bad)
    assert not bad_rep.valid and bad_rep.reason == "non_media_response_body"

    # Valid M4A ftyp header passes size + container + SHA-256 verification.
    good = tmp_path / "good.m4a"
    good.write_bytes(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A mp42" + b"\x11" * 5000)
    good_rep = download_manager.validate_downloaded_file(
        good, expected_size_bytes=good.stat().st_size
    )
    assert good_rep.valid and good_rep.container_format == "mp4_m4a" and len(good_rep.sha256) == 64


def test_nagada_sang_dhol_corrupt_repeat_detection_and_cache_isolation(tmp_path: Path) -> None:
    """Nagada Sang Dhol: catch duplicated segment concatenation & block concurrent cache overwrite."""
    rate = 6000
    rng = np.random.default_rng(88)
    natural = rng.normal(0.0, 0.25, size=20 * rate).astype(np.float32)
    is_rep, _ = download_manager.detect_corrupt_repetition(natural, rate)
    assert not is_rep

    corrupt = natural.copy()
    corrupt[8 * rate : 12 * rate] = corrupt[4 * rate : 8 * rate]
    is_rep2, reason = download_manager.detect_corrupt_repetition(corrupt, rate)
    assert is_rep2 and reason is not None

    # Cache coordinator prevents simultaneous write collision on same track key.
    coord = download_manager.CacheCoordinator(tmp_path / "cache")
    ev1, owner1 = coord.acquire("nagada_sang_dhol")
    ev2, owner2 = coord.acquire("nagada_sang_dhol")
    assert owner1 and not owner2 and ev1 is ev2
    coord.release("nagada_sang_dhol", ev1)
    _, owner3 = coord.acquire("nagada_sang_dhol")
    assert owner3

    # Truncated download rejected cleanly.
    trunc = tmp_path / "trunc.m4a"
    trunc.write_bytes(b"\x00\x00\x00\x18ftypM4A " + b"\x01" * 5000)
    t_rep = download_manager.validate_downloaded_file(trunc, expected_size_bytes=10000)
    assert not t_rep.valid and "size_mismatch" in (t_rep.reason or "")


def test_device_detection_calibration_isolation_and_eq_modes(tmp_path: Path) -> None:
    """Headphones/BT/Speaker inference, conservative calibration, and Bass/Treble EQ benchmarks."""
    dtype, _ = device_profile.infer_output_device("WH-1000XM5 Bluetooth Headphones", "WASAPI")
    assert dtype == device_profile.OutputDeviceType.BLUETOOTH_A2DP
    udtype, reason = device_profile.infer_output_device("Primary Sound Driver", "DirectSound")
    assert udtype == device_profile.OutputDeviceType.UNKNOWN
    assert "does_not_expose" in reason

    store = device_profile.DeviceCalibrationStore(tmp_path / "devcal.json")
    bt_prof, _ = store.profile_for("bt_xm5", device_profile.OutputDeviceType.BLUETOOTH_A2DP)
    # Must ignore unverified sync & outliers, require >=3 verified samples
    assert not bt_prof.record_verified_measurement(
        210.0, sync_verified=False, alignment_confidence=0.9, id_confidence=0.9, signal_usable=True
    )
    for val in (212.0, 206.0, 209.0):
        assert bt_prof.record_verified_measurement(
            val,
            sync_verified=True,
            alignment_confidence=0.88,
            id_confidence=0.95,
            signal_usable=True,
        )
    assert not bt_prof.record_verified_measurement(
        335.0, sync_verified=True, alignment_confidence=0.88, id_confidence=0.95, signal_usable=True
    )
    assert 206.0 <= bt_prof.active_correction_ms() <= 212.0

    # Switching back to built-in speaker switches profile cleanly without reusing BT offset
    spk_prof, switched = store.profile_for(
        "built_in", device_profile.OutputDeviceType.BUILT_IN_SPEAKER
    )
    assert switched and spk_prof.active_correction_ms() == 0
    store.save()
    store2 = device_profile.DeviceCalibrationStore(tmp_path / "devcal.json")
    bt_reloaded, _ = store2.profile_for("bt_xm5", device_profile.OutputDeviceType.BLUETOOTH_A2DP)
    assert bt_reloaded.active_correction_ms() == bt_prof.active_correction_ms()

    # Bass Focus vs Treble Focus real-time EQ measurements
    fs = 48000
    t = np.arange(fs // 2, dtype=np.float32) / fs
    low = np.sin(2 * np.pi * 80.0 * t).astype(np.float32)
    high = np.sin(2 * np.pi * 6500.0 * t).astype(np.float32)

    eq_bass = effects.BiquadShelfFilter(effects.AudioMode.BASS_FOCUS, fs, channels=1)
    t0 = time.perf_counter()
    low_b = eq_bass.process_block(low.copy())
    bass_ms = (time.perf_counter() - t0) * 1000.0
    high_b = effects.BiquadShelfFilter(effects.AudioMode.BASS_FOCUS, fs, channels=1).process_block(
        high.copy()
    )
    assert (
        float(np.sqrt(np.mean(low_b[2000:] ** 2)))
        > float(np.sqrt(np.mean(high_b[2000:] ** 2))) * 1.4
    )

    eq_treb = effects.BiquadShelfFilter(effects.AudioMode.TREBLE_FOCUS, fs, channels=1)
    high_t = eq_treb.process_block(high.copy())
    low_t = effects.BiquadShelfFilter(effects.AudioMode.TREBLE_FOCUS, fs, channels=1).process_block(
        low.copy()
    )
    assert (
        float(np.sqrt(np.mean(high_t[2000:] ** 2)))
        > float(np.sqrt(np.mean(low_t[2000:] ** 2))) * 1.4
    )
    print(f"V16_BENCHMARK eq_500ms_cpu_ms={bass_ms:.2f}")


def test_vocal_isolation_feasibility_benchmark() -> None:
    """Measure STFT Mid-Side vocal isolation limitations honestly on centered drums vs mono."""
    fs = 16000
    t = np.arange(fs, dtype=np.float32) / fs
    vocal = 0.4 * np.sin(2 * np.pi * 520.0 * t)
    # Centered kick/snare (0 pan) + wide synth (hard panned)
    drum_center = 0.4 * np.sin(2 * np.pi * 110.0 * t)
    guitar = 0.35 * np.sin(2 * np.pi * 1100.0 * t)
    mix = np.column_stack([vocal + drum_center + guitar, vocal + drum_center - guitar]).astype(
        np.float32
    )
    rep = effects.evaluate_vocal_isolation_feasibility(mix, vocal, drum_center + guitar, fs)
    assert not rep.practical_for_realtime
    mono_rep = effects.evaluate_vocal_isolation_feasibility(vocal, vocal, guitar, fs)
    assert not mono_rep.practical_for_realtime and "mono" in mono_rep.limitation
    print(
        f"V16_BENCHMARK vocal_proto_ms={rep.processing_ms:.2f} "
        f"suppression_db={rep.accompaniment_suppression_db:.2f}"
    )
