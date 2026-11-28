#ifdef NDEBUG
#undef NDEBUG
#endif

#include "downloader.hpp"
#include "echo_cancel.hpp"
#include "effects.hpp"
#include "engine.hpp"
#include "fingerprint.hpp"
#include "lyrics.hpp"
#include "matcher.hpp"
#include "online.hpp"
#include "playback_timing.hpp"
#include "recognition.hpp"
#include "storage.hpp"
#include "utf8_path.hpp"

#include <barrier>
#include <cassert>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <random>
#include <thread>
#include <vector>

namespace fs = std::filesystem;
using namespace songsync;

namespace {
struct TestDirectory {
    fs::path path = fs::temp_directory_path() / ("song-sync-test-" + std::to_string(
        std::chrono::steady_clock::now().time_since_epoch().count()));

    TestDirectory() { fs::create_directory(path); }
    ~TestDirectory() {
        std::error_code ec;
        fs::remove_all(path, ec);
    }
};

std::vector<float> musical_track(uint32_t seed, int seconds, int rate) {
    std::mt19937 rng(seed);
    std::uniform_real_distribution<float> dist(-1.0f, 1.0f);
    std::vector<float> out(static_cast<size_t>(seconds) * rate);
    double phase1 = 0.0, phase2 = 0.0;
    for (size_t i = 0; i < out.size(); ++i) {
        double t = static_cast<double>(i) / rate;
        if (i % (rate / 4) == 0) {
            phase1 = 220.0 + 180.0 * (dist(rng) * 0.5f + 0.5f);
            phase2 = 440.0 + 360.0 * (dist(rng) * 0.5f + 0.5f);
        }
        double env = 0.6 + 0.4 * std::sin(2.0 * 3.14159265 * 2.0 * t);
        out[i] = static_cast<float>(env * (0.45 * std::sin(2.0 * 3.14159265 * phase1 * t) +
                                           0.35 * std::sin(2.0 * 3.14159265 * phase2 * t) +
                                           0.20 * dist(rng)));
    }
    return out;
}

void test_matcher_low_volume_rumble_and_disambig() {
    int rate = Matcher::RATE;
    auto track = musical_track(521, 40, rate);
    Matcher matcher(track);

    int offset = 18 * rate;
    std::vector<float> rumble_query(8 * rate);
    std::mt19937 rng(8801);
    std::uniform_real_distribution<float> dist(-0.5f, 0.5f);
    for (size_t i = 0; i < rumble_query.size(); ++i) {
        double t = static_cast<double>(i) / rate;
        double rumble = 0.008 * std::sin(2.0 * 3.14159265 * 65.0 * t) +
                        0.006 * std::sin(2.0 * 3.14159265 * 110.0 * t);
        rumble_query[i] = static_cast<float>(0.0025 * track[offset + i] + rumble + 0.0012 * dist(rng));
    }

    Matcher::Hit hit;
    assert(matcher.track_range(rumble_query, 12 * rate, 24 * rate, "hint_lowvol", hit, 0.14, 1.22));
    assert(std::abs(hit.start - offset) <= 4);

    std::vector<float> slice(rumble_query.begin() + 5 * rate, rumble_query.end());
    Matcher::Hit track_hit;
    assert(matcher.track(slice, 23 * rate, Matcher::TRACK_RADIUS, track_hit));
    assert(std::abs(track_hit.start - 23 * rate) <= 4);

    Matcher::Hit wide_hit;
    assert(matcher.track_wide(rumble_query, offset + rate, 2 * rate, wide_hit));
    assert(std::abs(wide_hit.start - offset) <= 4);

    std::vector<float> next_query(8 * rate);
    int next_off = offset + 2 * rate;
    for (size_t i = 0; i < next_query.size(); ++i) {
        double t = static_cast<double>(i) / rate;
        double rumble = 0.008 * std::sin(2.0 * 3.14159265 * 65.0 * t) +
                        0.006 * std::sin(2.0 * 3.14159265 * 110.0 * t);
        next_query[i] = static_cast<float>(0.0025 * track[next_off + i] + rumble + 0.0010 * dist(rng));
    }
    Matcher::Hit disambig;
    assert(matcher.disambiguate_candidates(next_query, {{offset, 0.18, "fft_lowvol"}}, 2 * rate, (250 * rate) / 1000, disambig));
    assert(std::abs(disambig.start - next_off) <= 4);

    auto unrelated = musical_track(997, 10, rate);
    std::vector<float> wrong(8 * rate);
    for (size_t i = 0; i < wrong.size(); ++i) {
        double t = static_cast<double>(i) / rate;
        double rumble = 0.008 * std::sin(2.0 * 3.14159265 * 65.0 * t) +
                        0.006 * std::sin(2.0 * 3.14159265 * 110.0 * t);
        wrong[i] = static_cast<float>(0.0025 * unrelated[i] + rumble);
    }
    assert(!matcher.track_range(wrong, 12 * rate, 24 * rate, "hint_lowvol", hit, 0.14, 1.22));
    assert(!matcher.track_wide(wrong, offset, 2 * rate, wide_hit));
    std::cout << "test_matcher_low_volume_rumble_and_disambig passed\n";
}

void test_fingerprint_and_recognition() {
    std::vector<int16_t> samples(16000 * 3);
    for (size_t i = 0; i < samples.size(); ++i) {
        double t = static_cast<double>(i) / 16000.0;
        samples[i] = static_cast<int16_t>(12000.0 * std::sin(2.0 * 3.14159265 * 880.0 * t));
    }
    auto norm = prepare_smart_fast_lookup_clip(samples, 1e-4);
    assert(norm.size() == samples.size());
    auto fp = OnlineFingerprint::encode(norm);
    assert(fp.rfind("data:audio/vnd.shazam.sig;base64,", 0) == 0);

    assert(!OnlineService::is_confident_match(2500, 1, 0.0, 0.0));
    assert(OnlineService::is_confident_match(4500, 2, 0.002, -0.001));
    assert(RecognitionEvidence::agrees("k1", 10.0, 1'000'000'000LL, "k1", 12.1, 3'000'000'000LL));
    assert(!RecognitionEvidence::agrees("k1", 10.0, 1'000'000'000LL, "k1", 25.0, 3'000'000'000LL));
    std::cout << "test_fingerprint_and_recognition passed\n";
}

void test_effects_and_timing() {
    FadeEnvelope fade(48000, 100.0, 100.0);
    double g0 = fade.next_sample_gain();
    assert(g0 >= 0.0 && g0 <= 1.0);
    BiquadShelfFilter eq(AudioMode::VocalFocus, 48000, 2);
    double l = 0.0, r = 0.0;
    eq.process_stereo_frame(1000.0, 1000.0, l, r);
    assert(std::isfinite(l) && std::isfinite(r));

    PlaybackTiming::SyncTracker tr;
    tr.on_playback_started("Song", 1'000'000'000LL, false);
    tr.record_verified_observation(2'000'000'000LL, 10.0, 0.6, false);
    tr.record_verified_observation(3'000'000'000LL, 15.0, 0.65, false);
    assert(tr.state == PlaybackTiming::SyncState::Synced);
    std::cout << "test_effects_and_timing passed\n";
}

void test_lyrics_and_downloader() {
    auto lines = LyricsService::parse_lrc("[00:10.50]Hello world\n[00:15.00]Next line");
    assert(lines.size() == 2);
    assert(lines[0].time_ms == 10500);
    auto cue = LyricsService::compute_cue(lines, 12000);
    assert(cue.line_index == 0);

    std::string live_exp = Downloader::normalized("Kasih Sayang Kepada Orang Tua (Live Version)");
    assert(!Downloader::has_forbidden_alternate(
        Downloader::normalized("Mawang - Kasih Sayang Kepada Orang Tua (Official Live Video)"), live_exp));
    std::string studio_exp = Downloader::normalized("Dreams");
    assert(Downloader::has_forbidden_alternate(
        Downloader::normalized("Fleetwood Mac - Dreams (Official Live Video)"), studio_exp));
    std::cout << "test_lyrics_and_downloader passed\n";
}

void test_storage_lru_and_library() {
    TestDirectory temp;
    const auto& tmp = temp.path;

    const auto dummy_path = tmp / u8"\u0BAA\u0BBE\u0B9F\u0BB2\u0BCD.audio";
    const auto dummy = path_to_utf8(dummy_path);
    { std::ofstream f(dummy_path, std::ios::binary); f << "audio-bytes"; }

    RecentAudioCache cache(path_to_utf8(tmp / "cache"));
    cache.put("k1", "Song 1", "A1", false, "", false, 0, dummy);
    cache.put("k2", "Song 2", "A2", false, "", false, 0, dummy);
    cache.put("k3", "Song 3", "A3", false, "", false, 0, dummy);
    cache.put("k4", "Song 4", "A4", false, "", false, 0, dummy);
    assert(cache.size() == 3);
    RecentAudioCache::Entry out;
    assert(!cache.find("k1", "Song 1", "A1", false, out));
    assert(cache.find("k4", "Song 4", "A4", false, out));

    UploadLibrary lib(path_to_utf8(tmp / "uploads"));
    auto d = lib.add_upload_from_file(dummy, "My Song", "My Artist", "", 120000);
    assert(d.songs.size() == 1);
    assert(d.songs[0].file_name == path_to_utf8(dummy_path.filename()));
    assert(fs::exists(path_from_utf8(lib.song_file_path(d.songs[0].id))));
    auto pl = lib.create_playlist("Favs");
    d = lib.add_song_to_playlist(pl.id, d.songs[0].id);
    assert(d.playlists.size() == 1 && d.playlists[0].song_ids.size() == 1);

    std::barrier edit_start(2);
    auto add_playlists = [&](const std::string& name) {
        for (int i = 0; i < 12; ++i) {
            edit_start.arrive_and_wait();
            lib.create_playlist(name + std::to_string(i));
        }
    };
    std::thread first(add_playlists, "First ");
    std::thread second(add_playlists, "Second ");
    first.join();
    second.join();

    {
        std::ofstream db(tmp / "uploads" / "uploads.db", std::ios::app);
        db << "P\tbroken\tTruncated playlist\tinvalid\t\n";
    }
    assert(lib.load().playlists.size() == 25);
    std::cout << "test_storage_lru_and_library passed\n";
}

void test_engine_state_and_lifecycle() {
    TestDirectory temp;
    SyncEngine engine(path_to_utf8(temp.path / u8"Biblioth\u00E8que"), path_to_utf8(temp.path / "cache"));
    auto st = engine.get_state_json();
    assert(st.contains("active") && !st["active"].get<bool>());
    assert(st.contains("mic_active") && !st["mic_active"].get<bool>());
    assert(st.contains("identifying") && !st["identifying"].get<bool>());
    assert(st.contains("started") && !st["started"].get<bool>());
    assert(st.contains("paused") && !st["paused"].get<bool>());
    assert(st.value("sync_state", "") == "IDLE");

    engine.set_volume(0.85);
    auto st2 = engine.get_state_json();
    assert(std::abs(st2["settings"]["volume"].get<double>() - 0.85) < 1e-4);

    engine.stop_session("App closed");
    auto st3 = engine.get_state_json();
    assert(st3.value("status", "") == "App closed");
    assert(!st3["active"].get<bool>());
    assert(!engine.start_uploaded_song("missing-id"));

    const auto invalid = temp.path / "invalid.wav";
    { std::ofstream out(invalid); out << "invalid audio"; }
    assert(!engine.upload_audio_file(path_to_utf8(invalid)).value("ok", true));
    assert(!engine.upload_audio_file(path_to_utf8(temp.path / "missing.wav")).value("ok", true));
    assert(engine.get_library_json("")["uploads"].empty());

    const auto wav = temp.path / u8"Artist - \u0BAA\u0BBE\u0B9F\u0BB2\u0BCD.wav";
    {
        // One second of 48 kHz mono, 16-bit PCM.
        const char header[] = "RIFF\x24\x77\x01\0WAVEfmt \x10\0\0\0\x01\0\x01\0"
                              "\x80\xbb\0\0\0\x77\x01\0\x02\0\x10\0data\0\x77\x01\0";
        std::ofstream out(wav, std::ios::binary);
        out.write(header, sizeof(header) - 1);
        out << std::string(96000, '\0');
    }
    assert(engine.upload_audio_file(path_to_utf8(wav)).value("ok", false));
    const auto library = engine.get_library_json("");
    const auto& uploads = library["uploads"];
    assert(uploads.size() == 1);
    assert(uploads[0]["title"] == path_to_utf8(wav.stem()).substr(9));
    assert(uploads[0]["artist"] == "Artist");
    assert(uploads[0]["duration_ms"] == 1000);

    std::cout << "test_engine_state_and_lifecycle passed\n";
}
} // namespace

int main() {
    test_matcher_low_volume_rumble_and_disambig();
    test_fingerprint_and_recognition();
    test_effects_and_timing();
    test_lyrics_and_downloader();
    test_storage_lru_and_library();
    test_engine_state_and_lifecycle();
    std::cout << "ALL C++20 SONG_SYNC TESTS PASSED\n";
    return 0;
}
