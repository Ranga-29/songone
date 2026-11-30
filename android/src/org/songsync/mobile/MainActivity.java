package org.songsync.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.graphics.drawable.ColorDrawable;
import android.widget.PopupMenu;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.songsync.mobile.MobileUi.Action;
import org.songsync.mobile.MobileUi.Tab;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class MainActivity extends Activity {
    private static final int AUDIO_PICKER = 1;
    private static final int MIC_PERMISSION = 2;
    private static final int EXPORT_LOG = 3;
    private static final int MIC_RATE = 16000;
    private static final int[] ONLINE_CHECK_SECONDS = {2, 4, 6, 9, 13, 18, 24, 30};
    private static final int[] FAST_ONLINE_CHECK_SECONDS = {2, 4, 6, 9, 13, 17, 19};
    private static final int ONLINE_SAMPLES = 12 * MIC_RATE;
    private static final int MAX_LOOKUP_SAMPLES = 30 * MIC_RATE;
    private static final int IDENTITY_CHECK_SAMPLES = 8 * MIC_RATE;
    private static final int FAST_IDENTITY_CHECK_SAMPLES = 5 * MIC_RATE;
    private static final int FAST_RAPID_IDENTITY_CHECK_SAMPLES = 4 * MIC_RATE;
    private static final int QUERY_SAMPLES = 8 * Matcher.RATE;
    private static final int SHORT_QUERY_SAMPLES = 5 * Matcher.RATE;
    private static final int EARLY_QUERY_SAMPLES = 3 * Matcher.RATE;
    private static final int MIN_RECORDING_SAMPLES = 6 * Matcher.RATE;
    private static final int TRACKING_SAMPLES = (7 * Matcher.RATE) / 2;
    private static final String PREFS_NAME = "song_sync_prefs";
    private static final String UI_TAB = "active_tab";
    private static final String NO_RECORDING = "No recording selected";
    private static final String PLAYER_IDLE = "Choose a recording or identify a song to get started.";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService logWriter = Executors.newSingleThreadExecutor();
    private final Runnable notificationStop = () -> ui.post(() -> {
        if (!isDestroyed() && this.session != null) finishSession("Stopped.");
    });
    private volatile Session session;
    private volatile PcmPlayer pcmPlayer;
    private volatile int advanceMs;
    private volatile boolean started;
    private volatile boolean calibrating;
    private boolean identifyAfterPermission;
    private boolean calibrateAfterPermission;
    private Uri selected;
    private String selectedRecordingName = NO_RECORDING;
    private Bitmap selectedCover;
    private Bitmap onlineCover;
    private URI onlineCoverUri;
    private String selectedTitle = "";
    private String selectedArtist = "";
    private String selectedAlbum = "";
    private int selectedDurationMs;
    private File downloaded;
    private int audioImportGeneration;
    private volatile OnlineService.Track cachedDownloadedTrack;
    private volatile File cachedDownloadedFile;
    private volatile AudioInput.Decoded cachedDecoded;
    private volatile Matcher cachedMatcher;
    private volatile boolean cachedHqUpgraded;
    private volatile String cachedHqVideoUrl = "";
    private volatile AudioInput.Decoded cachedHqDecoded;
    private volatile int cachedHqShiftSamples6k;
    private MobileUi mobile;
    private View playerArtSpace;
    private MobileUi.PlayerArtCard playerArtCard;
    private MobileUi.Artwork identifyArtwork;
    private LinearLayout homeActivity;
    private View homeFile;
    private View homeSettings;
    private HomeSongSearch songSearch;
    private TextView identifyStatus;
    private TextView settingsStatus;
    private AlertDialog settingsDialog;
    private ScrollView settingsPopupScroll;
    private Button playerLookup;
    private MobileUi.ActionButton playerIdentify;
    private volatile String trackLabel = NO_RECORDING;
    private TextView playerTitle;
    private TextView playerArtist;
    private TextView playerAlbum;
    private TextView status;
    private View statusDot;
    private MobileUi.ActionButton lyricsToggle;
    private PopupWindow playerMenuPopup;
    private MobileUi.VerticalVolumeSlider activeVolumeSlider;
    private ImageView lyricsMiniCover;
    private TextView lyricsMiniTitle;
    private TextView lyricsMiniArtist;
    private TextView lyricsPlaybackStatus;
    private TextView position;
    private TextView remaining;
    private Button timing;
    private LinearLayout timingPopupContent;
    private AlertDialog timingDialog;
    private TextView playerOffset;
    private Button playerMore;
    private Button earlier;
    private Button later;
    private SeekBar progress;
    private Button choose;
    private MobileUi.ActionButton listen;
    private Button pause;
    private Button retryActionButton;
    private volatile Runnable lastDownloadRetry;
    private final ArrayDeque<RejectedAudio> rejectedAudio = new ArrayDeque<>();
    private Button audioModeButton;
    private Button channelModeButton;
    private Switch hqModeButton;
    private Switch cleanModeButton;
    private Switch cacheRecentSongsButton;
    private Switch fastModeHomeButton;
    private Switch fastModeSettingsButton;
    private Button resetDeviceCalButton;
    private TextView outputDeviceStatus;
    private volatile AudioEffects.AudioMode activeAudioMode = AudioEffects.AudioMode.NORMAL;
    private volatile ChannelRouting.Mode activeChannelRouting = ChannelRouting.Mode.STEREO;
    private volatile boolean hqModeEnabled = true;
    private volatile boolean cleanModeEnabled;
    private volatile boolean cacheRecentSongsEnabled = true;
    private volatile boolean fastModeEnabled;
    private volatile boolean cachedCleanMode;
    private RecentAudioCache recentAudioCache;
    private HistoryStore historyStore;
    private volatile List<HistoryEntry> historyEntries = new ArrayList<>();
    private Runnable onHistoryUpdatedHook;
    private UploadLibrary uploadLibrary;
    private volatile UploadLibrary.Data uploadData = new UploadLibrary.Data(
        Collections.emptyList(), Collections.emptyList());
    private MobileUi.TextField librarySearchField;
    private String librarySearchQuery = "";
    private LinearLayout libraryPlaylistsContainer;
    private LinearLayout libraryUploadsContainer;
    private LinearLayout libraryHistoryContainer;
    private final DeviceCalibration.Manager deviceCalibration = new DeviceCalibration.Manager();
    private AudioDeviceCallback deviceCallback;
    private volatile String activeOutputRouteLabel = "";
    private LinearLayout lyricsCard;
    private TextView lyricsHeader;
    private Button lyricsSubtitleToggle;
    private TextView lyricsPrev;
    private LyricSweepView lyricsCurrent;
    private LinearLayout lyricRows;
    private LinearLayout playerTrackDetails;
    private Session lyricClockSession;
    private int lastLyricPosition = -1;
    private LyricsService.Lyrics displayedLyrics;
    private LyricsService.Translation displayedTranslation;
    private int displayedLyricIndex = Integer.MIN_VALUE;
    private int displayedGuide;
    private LyricsService.Lyrics guideLyrics, plainLyrics;
    private LyricsService.Translation guideTranslation, plainTranslation;
    private final LyricReading readings = new LyricReading();
    private static final int ORIGINAL = 0, PRONUNCIATION = 1, TRANSLATION = 2;
    private int preferredGuide = PRONUNCIATION, activeGuide, plainGuide = -1;
    private boolean canRead, canTranslate;
    private TextView lyricsSubtitle;
    private TextView lyricsNext1;
    private TextView lyricsNext2;
    private TextView lyricsPlain;
    private ScrollView lyricsPlainScroll;
    private boolean lyricsVisible;
    private volatile LyricsService.Lyrics activeLyrics;
    private volatile LyricsService.Lyrics rawFetchedLyrics;
    private volatile LyricsService.Translation activeLyricsTranslation;
    private volatile String lyricsStatusText = "";
    private volatile String lyricsRequestKey = "";
    private volatile int lyricsRequestDurationSec = -1;
    private int lastLoggedLyricIdx = Integer.MIN_VALUE;
    private int lastLoggedLyricEffPosMs = Integer.MIN_VALUE;
    private long lastLoggedLyricAtNs = 0L;
    private String lastLoggedLyricReqKey = "";
    private int lyricBackwardJumps;
    private String lastLyricBackwardDesc = "";
    private Button lyricsDiagToggle;
    private ScrollView lyricsDiagScroll;
    private TextView lyricsDiagView;
    private boolean lyricsDiagOpen;
    private int activeLyricsAltIndex;
    private volatile int lyricsAutoShiftMs;
    private long lyricsAutoShiftSessionId = -1L;
    private LyricsService.Lyrics lyricsAutoShiftTarget;
    private volatile String lyricsStudioRefetchKey = "";
    private volatile int cachedIntroShiftMs;
    private volatile boolean cachedHasIntroShift;
    private final float[] vizSpectrum = new float[28];
    private final float[] vizWave = new float[64];
    private final float[] vizInputScratch = new float[256];
    private final float[] vizWindow = new float[128];
    private final float[] vizCosCache = new float[28 * 128];
    private final float[] vizSinCache = new float[28 * 128];
    private boolean vizTrigInitialized;
    private Button calibrateSpeaker;
    private Button online;
    private Button markIssue;
    private Button exportLog;
    private Switch devToggle;
    private Button devClear;
    private TextView devPanel;
    private final ArrayDeque<String> devLines = new ArrayDeque<>(14);
    private volatile boolean devMode;
    private TextView logStatus;
    private TextView settingsLogStatus;
    private SyncLog syncLog;
    private LyricsDiagStore lyricsDiagStore;
    private volatile List<LyricsDiagStore.Entry> lyricsDiagEntries = Collections.emptyList();
    private String versionName;
    private TextView onlineResult;
    private Button openVideo;
    private OnlineService.Track foundTrack;
    private OnlineService.Track pendingSearchTrack;
    private int pendingSearchDurationMs;
    private String lastNotifTitle = "";
    private String lastNotifStatus = "";
    private boolean notificationPermissionRequested;
    private String lastAnnouncedStatusKey = "";

    private static final class Session {
        private static final int TIMELINE_LIMIT = 20;
        private static final AtomicLong NEXT_SESSION_ID = new AtomicLong();
        final long sessionId = System.currentTimeMillis() * 100L + (NEXT_SESSION_ID.incrementAndGet() % 100L);
        final Uri file;
        final boolean downloadedAudio;
        final long startedAtNs = System.nanoTime();
        private final ArrayDeque<JSONObject> timeline = new ArrayDeque<>(TIMELINE_LIMIT);
        private final ArrayList<Double> absErrorsMs = new ArrayList<>();
        volatile AudioInput.Decoded decoded;
        volatile AudioInput.Stream stream;
        volatile PreparedStream preparedStream;
        volatile String trackLabel = "";
        volatile long readyAtNs;
        volatile long firstLockAtNs;
        volatile boolean startLogged;
        volatile boolean summaryLogged;
        volatile Observation sync;
        volatile Observation pending;
        volatile boolean paused;
        volatile boolean sourcePaused;
        volatile boolean awaitingResync;
        volatile boolean matching;
        volatile boolean uncertain;
        volatile boolean captureActive = true;
        volatile long lastRealMatchNs;
        volatile long lastTrailingMatchNs;
        volatile int trailingMisses;
        volatile int rawOnlySpeakerStreak;
        volatile long pausedAtNs;
        volatile long unmatchedMusicStartNs;
        volatile boolean autoScanTriggered;
        volatile long sameRecordingConfirmedAtNs;
        volatile long speakerRelockStartedNs;
        volatile long speakerRelockUntilNs;
        final float[] micVizSamples = new float[256];
        volatile long micVizAtNs;
        volatile OnlineService.Track discoveredTrack;
        volatile String hqVideoUrl = "";
        volatile String hqTrackTitle = "";
        volatile String hqTrackArtist = "";
        volatile boolean hqUpgradeStarted;
        volatile boolean hqUpgraded;
        volatile boolean cleanMode;
        volatile boolean fastMode;
        volatile boolean shortTrack;
        volatile boolean trackIsExplicit;
        volatile AudioInput.Decoded preDecoded;
        volatile Matcher preMatcher;
        final PlaybackTiming.SyncTracker syncTracker = new PlaybackTiming.SyncTracker();
        final MultiHypothesisTracker multiTracker = new MultiHypothesisTracker();
        volatile MultiHypothesisTracker.ChromaIndex chromaIndex;
        volatile int localSeekHintSample = -1;
        volatile long localSeekHintAtNs;
        volatile boolean liveLinkOpened;
        volatile Matcher.Hit[] chorusCandidates;
        volatile long chorusCapturedAtNs;
        volatile int pendingChromaSample = -1;
        volatile long pendingChromaAtNs;
        volatile double pendingChromaCosine;
        volatile String lastLoggedDevKey = "";
        volatile int initialMisses;
        volatile boolean devWasSynced;
        volatile long devUnsyncStartNs;
        volatile String lastCheckOutcome = "none";
        volatile long lastCheckAtNs;
        volatile long lastCaptureAgeMs = -1;
        volatile double lastMicDbfs = Double.NaN;
        volatile int consecutiveMisses;
        volatile int speakerHoldStreak;
        volatile long lastLargeJumpAtNs;
        volatile double lastLargeJumpShiftMs;
        volatile int micSampleRate;
        volatile String micAudioSource = "";
        volatile long micTimestampDelayMs = -1;
        volatile long micTimestampRawOffsetMs = Long.MIN_VALUE;
        volatile int markCount;
        final SpeakerSync.EchoBuffer echoBuffer = new SpeakerSync.EchoBuffer();
        volatile int autoSpeakerOffsetMs;
        volatile String speakerProbeState = "idle";
        volatile int probeFirstLagMs;
        volatile long probeFirstAtNs;
        volatile long probeVerifyStartNs;
        volatile int probeStartAdvanceMs;
        volatile double shazamOffsetSec = Double.NaN;
        volatile long shazamClipStartNs;
        volatile int preVerifiedIntroShiftMs;
        volatile boolean hasPreVerifiedIntroShift;
        volatile LyricAligner.VocalFeatures vocalFeatures;
        final Object vocalFeaturesLock = new Object();
        volatile PreCapture preCapture;
        volatile AudioRecord activeMic;
        volatile long quietStartNs;
        volatile long quietAccumNs;
        volatile long continuousQuietStartNs;
        volatile long weakMusicStartNs;
        volatile double noiseFloorRms = 1e-4;
        volatile double initialPreLockDbfs = Double.NaN;
        volatile RecognitionState.Phase recognitionPhase = RecognitionState.Phase.LISTENING;
        final SongIdentityTracker identityTracker = new SongIdentityTracker();
        final AtomicBoolean identityCheckInFlight = new AtomicBoolean(false);
        final AtomicLong identityCheckSeq = new AtomicLong(0L);
        volatile long identityBackoffUntilMs;
        volatile String lockedRecordingKey = "";
        int totalChecks;
        int matchedChecks;
        int speakerHoldChecks;
        int noMatchChecks;
        int needsConfirmationChecks;
        int quietChecks;
        int endGuardRejectedChecks;
        int maxConsecutiveMisses;
        double scoreSum;
        double absErrorMaxMs;

        Session(Uri file) {
            this(file, false);
        }

        Session(Uri file, boolean downloadedAudio) {
            this.file = file;
            this.downloadedAudio = downloadedAudio;
        }

        String audioSource() {
            return stream != null ? "online_stream" : (downloadedAudio ? "online_download" : "local");
        }

        synchronized void recordCheckStat(String outcome, double score, Double absErrorMs, int misses) {
            totalChecks++;
            if (misses > maxConsecutiveMisses) maxConsecutiveMisses = misses;
            if ("matched".equals(outcome)) {
                matchedChecks++;
                if (Double.isFinite(score)) scoreSum += score;
                if (absErrorMs != null && Double.isFinite(absErrorMs)) {
                    double abs = Math.abs(absErrorMs);
                    absErrorsMs.add(abs);
                    if (abs > absErrorMaxMs) absErrorMaxMs = abs;
                }
            } else if ("speaker_hold".equals(outcome)) {
                speakerHoldChecks++;
            } else if ("needs_confirmation".equals(outcome)) {
                needsConfirmationChecks++;
            } else if ("quiet".equals(outcome)) {
                quietChecks++;
            } else if ("end_guard_rejected".equals(outcome)) {
                endGuardRejectedChecks++;
            } else {
                noMatchChecks++;
            }
        }

        synchronized void putSummaryFields(JSONObject target) throws JSONException {
            target.put("total_checks", totalChecks);
            target.put("matched_checks", matchedChecks);
            if (speakerHoldChecks > 0) {
                target.put("speaker_hold_checks", speakerHoldChecks);
            }
            target.put("no_match_checks", noMatchChecks);
            target.put("needs_confirmation_checks", needsConfirmationChecks);
            target.put("quiet_checks", quietChecks);
            if (endGuardRejectedChecks > 0) {
                target.put("end_guard_rejected_checks", endGuardRejectedChecks);
            }
            target.put("max_consecutive_misses", maxConsecutiveMisses);
            if (matchedChecks > 0) {
                target.put("score_avg", Math.round((scoreSum / matchedChecks) * 1000.0) / 1000.0);
            }
            if (!absErrorsMs.isEmpty()) {
                double sum = 0.0;
                for (double v : absErrorsMs) sum += v;
                ArrayList<Double> sorted = new ArrayList<>(absErrorsMs);
                Collections.sort(sorted);
                int p95Idx = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1);
                target.put("abs_error_ms_avg", Math.round((sum / sorted.size()) * 10.0) / 10.0);
                target.put("abs_error_ms_p95", Math.round(sorted.get(Math.max(0, p95Idx))));
                target.put("abs_error_ms_max", Math.round(absErrorMaxMs));
            }
        }

        synchronized void recordEvent(String type, JSONObject fields) {
            try {
                fields.put("at_ns", System.nanoTime());
                fields.put("event", type);
                if (timeline.size() >= TIMELINE_LIMIT) timeline.removeFirst();
                timeline.addLast(fields);
            } catch (JSONException ignored) {
            }
        }

        synchronized JSONArray snapshotTimeline(long markNs) {
            JSONArray array = new JSONArray();
            for (JSONObject item : timeline) {
                try {
                    JSONObject copy = new JSONObject(item.toString());
                    long atNs = copy.optLong("at_ns", markNs);
                    copy.remove("at_ns");
                    copy.put("dt_ms", Math.round((atNs - markNs) / 1_000_000.0));
                    array.put(copy);
                } catch (JSONException ignored) {
                }
            }
            return array;
        }
    }

    private static final class Observation {
        final int sample;
        final long atNs;
        final long capturedAtNs;
        final double score;
        final boolean timestamped;
        final String method;

        Observation(
            int sample, long atNs, long capturedAtNs, double score, boolean timestamped, String method
        ) {
            this.sample = sample;
            this.atNs = atNs;
            this.capturedAtNs = capturedAtNs;
            this.score = score;
            this.timestamped = timestamped;
            this.method = method;
        }

        double millisecondsAt(long nowNs) {
            return PlaybackTiming.positionAt(1000.0 * sample / Matcher.RATE, atNs, 1, nowNs);
        }

        double shiftFrom(Observation previous) {
            return previous == null ? Double.NaN : millisecondsAt(atNs) - previous.millisecondsAt(atNs);
        }
    }

    private static final class PlaybackPosition {
        final double milliseconds;
        final long atNs;
        final boolean timestamped;

        PlaybackPosition(double milliseconds, long atNs, boolean timestamped) {
            this.milliseconds = milliseconds;
            this.atNs = atNs;
            this.timestamped = timestamped;
        }
    }

    private static final class Snapshot {
        final float[] query;
        final float[] tracking;
        final long endNs;
        final boolean timestamped;

        Snapshot(float[] query, float[] tracking, long endNs, boolean timestamped) {
            this.query = query;
            this.tracking = tracking;
            this.endNs = endNs;
            this.timestamped = timestamped;
        }
    }

    private static final class Window implements AudioInput.Sink {
        private final float[] circular = new float[QUERY_SAMPLES];
        private int next;
        private int filled;
        private long endNs;
        private boolean timestamped;
        private long sequence;
        private final short[] circular16k = new short[ONLINE_SAMPLES];
        private final short[] resampleScratch16k = new short[2048];
        private int next16k;
        private int filled16k;
        private long end16kNs;
        private LookupResampler resampler16k;
        private int resamplerRate;

        static final class Clip16k {
            final short[] samples;
            final long endNs;

            Clip16k(short[] samples, long endNs) {
                this.samples = samples;
                this.endNs = endNs;
            }
        }

        synchronized void feed16k(short[] pcm, int count, int micRate, long batchEndNs) {
            if (pcm == null || count <= 0) return;
            if (resampler16k == null || resamplerRate != micRate) {
                resampler16k = new LookupResampler(micRate);
                resamplerRate = micRate;
            }
            int offset = 0;
            while (offset < count) {
                int step = Math.min(count - offset, resampleScratch16k.length);
                short[] chunk = offset == 0 && step == count
                    ? pcm : Arrays.copyOfRange(pcm, offset, offset + step);
                int produced = resampler16k.feed(chunk, step, resampleScratch16k, 0, resampleScratch16k.length);
                for (int i = 0; i < produced; i++) {
                    circular16k[next16k] = resampleScratch16k[i];
                    next16k = (next16k + 1) % circular16k.length;
                    if (filled16k < circular16k.length) filled16k++;
                }
                offset += step;
            }
            this.end16kNs = batchEndNs;
        }

        synchronized Clip16k snapshot16k(int length) {
            if (filled16k < length || end16kNs == 0L) return null;
            short[] out = new short[length];
            int start = (next16k + circular16k.length - length) % circular16k.length;
            int first = Math.min(length, circular16k.length - start);
            System.arraycopy(circular16k, start, out, 0, first);
            System.arraycopy(circular16k, 0, out, first, length - first);
            return new Clip16k(out, end16kNs);
        }

        @Override
        public synchronized void write(float sample) {
            circular[next] = sample;
            next = (next + 1) % circular.length;
            if (filled < circular.length) filled++;
        }

        synchronized void markBatch(long endNs, boolean timestamped) {
            this.endNs = endNs;
            this.timestamped = timestamped;
            sequence++;
            notifyAll();
        }

        synchronized void wake() {
            notifyAll();
        }

        synchronized void waitForUpdate(long timeoutMs) {
            long seq = sequence;
            try {
                if (sequence == seq) wait(timeoutMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        synchronized Snapshot snapshot(int queryLen, int trackLen) {
            if (filled < queryLen || endNs == 0) return null;
            return new Snapshot(latest(queryLen), latest(trackLen), endNs, timestamped);
        }

        synchronized Snapshot snapshotInitial(int minQueryLen, int maxQueryLen, int trackLen) {
            if (filled < minQueryLen || endNs == 0) return null;
            int qLen = Math.min(filled, maxQueryLen);
            int tLen = Math.min(filled, trackLen);
            return new Snapshot(latest(qLen), latest(tLen), endNs, timestamped);
        }

        private float[] latest(int length) {
            float[] result = new float[length];
            int start = (next + circular.length - length) % circular.length;
            int first = Math.min(length, circular.length - start);
            System.arraycopy(circular, start, result, 0, first);
            System.arraycopy(circular, 0, result, first, length - first);
            return result;
        }
    }

    private static final class PreCapture {
        final AudioRecord mic;
        final int micRate;
        final String micAudioSource;
        final Window window = new Window();
        final Object handoffLock = new Object();
        final AtomicReference<Session> owner = new AtomicReference<>();
        volatile boolean active = true;
        volatile boolean handedOff;
        volatile IOException micError;
        Thread thread;

        PreCapture(AudioRecord mic, int micRate, String micAudioSource, Session initialOwner) {
            this.mic = mic;
            this.micRate = micRate;
            this.micAudioSource = micAudioSource;
            this.owner.set(initialOwner);
        }

        void stop() {
            active = false;
            window.wake();
            stopMic(mic);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        syncLog = new SyncLog(getFilesDir());
        lyricsDiagStore = new LyricsDiagStore(getFilesDir());
        lyricsDiagEntries = lyricsDiagStore.loadNewestFirst();
        try {
            versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
            versionName = "unknown";
        }
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        preferredGuide = prefs().getInt("lyric_guide", PRONUNCIATION);
        devMode = prefs().getBoolean("dev_mode_logs", isStreamingPreview());
        hqModeEnabled = prefs().getBoolean("hq_mode_enabled", true);
        cleanModeEnabled = prefs().getBoolean("clean_mode_enabled", false);
        cacheRecentSongsEnabled = prefs().getBoolean("cache_recent_songs_enabled", true);
        fastModeEnabled = prefs().getBoolean("fast_mode_enabled", false);
        EmbeddedDownloader.warmUp(getApplicationContext());
        try {
            activeAudioMode = AudioEffects.AudioMode.valueOf(
                prefs().getString("audio_mode", AudioEffects.AudioMode.NORMAL.name()));
        } catch (IllegalArgumentException ignored) {
            activeAudioMode = AudioEffects.AudioMode.NORMAL;
        }
        activeChannelRouting = ChannelRouting.fromPref(
            prefs().getString("output_channel_mode", ChannelRouting.Mode.STEREO.name()));
        historyStore = new HistoryStore(getFilesDir());
        historyEntries = historyStore.load();
        uploadLibrary = new UploadLibrary(getFilesDir());
        uploadData = uploadLibrary.load();
        recentAudioCache = new RecentAudioCache(new File(getCacheDir(), "recent_sync_cache"));
        onHistoryUpdatedHook = this::refreshLibraryScreen;
        runOnLogWriter(() -> {
            deleteLegacyLibraryDir(new File(getFilesDir(), "library"));
            cleanupStaleTempAudio(getCacheDir());
            if (!cacheRecentSongsEnabled) recentAudioCache.clear();
        });
        deviceCalibration.loadJsonString(prefs().getString("device_cal_profiles_v2", ""));
        PlaybackKeepAliveService.setStopCallback(notificationStop);

        mobile = new MobileUi(this, this::toggleSync);
        mobile.onMiniDismiss = this::dismissMiniTask;
        mobile.onMiniTogglePlay = () -> {
            if (session != null && session.file == null) toggleOnline();
            else if (selected != null || session != null) toggleListening();
        };
        buildHomeScreen();
        buildPlayerScreen();
        buildLibraryScreen();
        buildSettingsPopupContent();
        refreshLibraryScreen();
        refreshCalibrateButton();
        refreshDevUi();
        refreshUiStatus();
        registerOutputRouteListener();
        refreshOutputDeviceStatus();
        Tab initial = Tab.IDENTIFY;
        if (savedInstanceState != null) {
            try {
                Tab restored = Tab.valueOf(savedInstanceState.getString(UI_TAB, Tab.IDENTIFY.name()));
                if (restored == Tab.IDENTIFY || restored == Tab.LIBRARY) initial = restored;
            } catch (IllegalArgumentException ignored) {
            }
        }
        mobile.show(initial);
        if (initial == Tab.IDENTIFY && savedInstanceState != null && savedInstanceState.containsKey("home_search")) {
            songSearch.restore(savedInstanceState.getString("home_search", ""));
        }
        ui.post(progressTick);
    }

    private void buildHomeScreen() {
        LinearLayout content = mobile.screen(Tab.IDENTIFY, "Home");
        LinearLayout homeDetails = mobile.column();
        songSearch = new HomeSongSearch(this, mobile, content, homeDetails,
            () -> cleanModeEnabled,
            result -> syncSearchedTrack(result.track, result.durationMs));
        mobile.onLeaveHome = songSearch::close;
        mobile.append(content, homeDetails, 0);
        LinearLayout hero = mobile.homeHero();
        LinearLayout introduction = mobile.row();
        LinearLayout introductionText = mobile.column();
        TextView headline = mobile.caption("Identify a song", 23, Color.WHITE);
        headline.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        mobile.append(introductionText, headline, 0);
        mobile.append(introductionText, mobile.caption(
            "Match music playing nearby and sync live lyrics.", 14, MobileUi.MUTED), 4);
        introduction.addView(introductionText, new LinearLayout.LayoutParams(0, -2, 1));
        identifyArtwork = mobile.new Artwork();
        identifyArtwork.setClickable(true);
        identifyArtwork.setFocusable(true);
        identifyArtwork.setContentDescription("Identify and sync");
        identifyArtwork.setOnClickListener(v -> toggleOnline());
        LinearLayout.LayoutParams artwork = new LinearLayout.LayoutParams(mobile.dp(80), mobile.dp(80));
        artwork.setMarginStart(mobile.dp(8));
        introduction.addView(identifyArtwork, artwork);
        mobile.append(hero, introduction, 0);
        online = mobile.button("Identify & sync", true, this::toggleOnline);
        mobile.append(hero, online, 12);
        fastModeHomeButton = mobile.toggleSwitch("Fast mode · 15s concert & rapid sync", fastModeEnabled, this::setFastMode);
        mobile.append(hero, fastModeHomeButton, 8);
        mobile.append(homeDetails, hero, 14);

        homeActivity = mobile.panel();
        identifyStatus = mobile.caption("", 14, MobileUi.MUTED);
        mobile.append(homeActivity, identifyStatus, 0);
        onlineResult = mobile.caption("", 18, Color.WHITE);
        onlineResult.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        onlineResult.setVisibility(View.GONE);
        mobile.append(homeActivity, onlineResult, 8);
        openVideo = mobile.button("Open YouTube", false, this::openVideo);
        openVideo.setVisibility(View.GONE);
        mobile.append(homeActivity, openVideo, 10);
        mobile.append(homeDetails, homeActivity, 10);
        homeActivity.setVisibility(View.GONE);

        homeFile = mobile.shortcut(Action.FOLDER, "Upload audio file", "Add a file to Library & sync",
            this::pickAudio);
        mobile.append(homeDetails, homeFile, 4);
        homeSettings = mobile.shortcut(Action.SETTINGS, "Settings", "Audio mode, calibration & preferences",
            this::showSettingsPopup);
        mobile.append(homeDetails, homeSettings, 8);
    }

    private void buildPlayerScreen() {
        LinearLayout content = mobile.screen(Tab.PLAYER, "Now Playing");
        FrameLayout media = new FrameLayout(this);
        playerArtCard = mobile.createPlayerArtCard(() -> {
            if (selected != null || foundTrack != null || session != null) toggleLyrics();
        });
        playerArtSpace = playerArtCard;
        int height = getResources().getConfiguration().screenHeightDp;
        float fontScale = getResources().getConfiguration().fontScale;
        int artworkHeight = Math.min(350, Math.max(130, height - 455
            - Math.round(70 * Math.max(0f, fontScale - 1f))));
        media.addView(playerArtSpace, new FrameLayout.LayoutParams(-1, mobile.dp(artworkHeight)));
        buildLyricsPanel(media);
        mobile.append(content, media, 0);

        playerTrackDetails = mobile.column();
        mobile.append(content, playerTrackDetails, 0);
        LinearLayout track = mobile.row();
        LinearLayout trackLabels = mobile.column();
        playerTitle = mobile.caption(NO_RECORDING, 22, Color.WHITE);
        playerTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        playerTitle.setLetterSpacing(-0.02f);
        playerTitle.setMaxLines(2);
        playerTitle.setEllipsize(TextUtils.TruncateAt.END);
        mobile.append(trackLabels, playerTitle, 0);
        playerArtist = mobile.caption("", 17, 0xd9ffffff);
        playerArtist.setMaxLines(1);
        playerArtist.setEllipsize(TextUtils.TruncateAt.END);
        playerArtist.setVisibility(View.GONE);
        mobile.append(trackLabels, playerArtist, 2);
        playerAlbum = mobile.caption("", 13, 0x8cffffff);
        playerAlbum.setMaxLines(1);
        playerAlbum.setEllipsize(TextUtils.TruncateAt.END);
        playerAlbum.setVisibility(View.GONE);
        mobile.append(trackLabels, playerAlbum, 2);
        track.addView(trackLabels, new LinearLayout.LayoutParams(0, -2, 1));

        playerMore = mobile.actionButton("More options", Action.MORE, 20, false, () -> showPlayerMenu(playerMore));
        playerMore.setBackground(mobile.ripple(0x26ffffff, Color.TRANSPARENT, 20));
        LinearLayout.LayoutParams moreParams = new LinearLayout.LayoutParams(mobile.dp(38), mobile.dp(38));
        moreParams.setMarginStart(mobile.dp(12));
        track.addView(playerMore, moreParams);
        mobile.append(playerTrackDetails, track, 10);
        mobile.setPlayerDragAreas(playerArtSpace, trackLabels);

        LinearLayout statusRow = mobile.row();
        statusDot = new View(this);
        statusDot.setBackground(mobile.surface(0xff30d158, Color.TRANSPARENT, 4));
        statusDot.setVisibility(View.GONE);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(mobile.dp(8), mobile.dp(8));
        dotLp.setMarginEnd(mobile.dp(8));
        statusRow.addView(statusDot, dotLp);
        status = mobile.caption(PLAYER_IDLE, 13, 0xd8ffffff);
        status.setMaxLines(2);
        status.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        mobile.append(playerTrackDetails, statusRow, 8);
        retryActionButton = mobile.button("Retry download", false, this::retryLastDownload);
        retryActionButton.setVisibility(View.GONE);
        mobile.append(playerTrackDetails, retryActionButton, 8);

        progress = new SeekBar(this);
        progress.setThumb(null);
        progress.setProgressDrawable(mobile.scrubberDrawable());
        progress.setSplitTrack(false);
        progress.setMinHeight(mobile.dp(6));
        progress.setMaxHeight(mobile.dp(6));
        progress.setPadding(0, mobile.dp(6), 0, mobile.dp(6));
        progress.setEnabled(false);
        mobile.append(playerTrackDetails, progress, 10);
        position = mobile.caption("0:00", 12, 0x99ffffff);
        position.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        remaining = mobile.caption("−0:00", 12, 0x99ffffff);
        remaining.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        remaining.setGravity(Gravity.END);
        playerOffset = mobile.caption("", 11, 0xccffffff);
        playerOffset.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        playerOffset.setGravity(Gravity.CENTER);
        playerOffset.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        updateTimeAccessibility(0, 0);
        mobile.actions(playerTrackDetails, 2, position, playerOffset, remaining);

        LinearLayout footer = mobile.playerFooter();
        lyricsToggle = mobile.actionButton("Lyrics", Action.LYRICS, 18, true, this::toggleLyrics);
        mobile.stylePlayerButton(lyricsToggle, false, false);
        LinearLayout.LayoutParams lyricsBtnLp = new LinearLayout.LayoutParams(-1, mobile.dp(40));
        lyricsBtnLp.bottomMargin = mobile.dp(10);
        footer.addView(lyricsToggle, lyricsBtnLp);
        listen = mobile.actionButton("Listen", Action.PLAY, 22, true, this::toggleListening);
        listen.setEnabled(false);
        playerIdentify = mobile.actionButton("Identify & sync", Action.IDENTIFY, 22, true, this::identifyFromPlayer);
        mobile.stylePlayerButton(listen, true, false);
        mobile.stylePlayerButton(playerIdentify, false, false);
        mobile.playerActions(footer, 0, listen, playerIdentify);

        playerLookup = mobile.button("View match on Home", false, () -> mobile.show(Tab.IDENTIFY));
        playerLookup.setVisibility(View.GONE);
        mobile.append(content, playerLookup, 10);

        buildTimingPopupContent();
    }

    private void buildTimingPopupContent() {
        timingPopupContent = mobile.column();
        timingPopupContent.setBackgroundColor(MobileUi.BACKGROUND);
        timingPopupContent.setPadding(mobile.dp(20), mobile.dp(10), mobile.dp(20), mobile.dp(10));
        mobile.append(timingPopupContent, mobile.caption(
            "If playback sounds slightly ahead or behind nearby music, nudge timing in 25 ms steps.",
            14, MobileUi.MUTED), 0);
        earlier = mobile.button("Play earlier (+25 ms)", false, () -> setAdvance(advanceMs + 25));
        earlier.setContentDescription("Play my audio 25 milliseconds earlier");
        later = mobile.button("Play later (−25 ms)", false, () -> setAdvance(advanceMs - 25));
        later.setContentDescription("Play my audio 25 milliseconds later");
        mobile.actions(timingPopupContent, 12, earlier, later);
        timing = mobile.button("Timing offset: 0 ms", false, () -> setAdvance(0));
        mobile.append(timingPopupContent, timing, 10);
        pause = mobile.button("Pause sync", false, this::toggleSync);
        pause.setEnabled(false);
        pause.setVisibility(View.GONE);
        mobile.append(timingPopupContent, pause, 0);
        markIssue = mobile.button("Mark sync issue", false, this::markSyncIssue);
        markIssue.setEnabled(false);
        mobile.append(timingPopupContent, markIssue, 8);
        logStatus = mobile.caption("", 14, MobileUi.MUTED);
        logStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        logStatus.setVisibility(View.GONE);
        mobile.append(timingPopupContent, logStatus, 8);
    }

    private void showTimingPopup() {
        if (isDestroyed() || isFinishing() || timingPopupContent == null) return;
        if (timingDialog != null && timingDialog.isShowing()) return;
        if (timingPopupContent.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) timingPopupContent.getParent()).removeView(timingPopupContent);
        }
        timingDialog = new AlertDialog.Builder(this)
            .setTitle("Sync timing")
            .setView(timingPopupContent)
            .setPositiveButton("Done", null)
            .create();
        timingDialog.show();
    }

    private void updateTimeAccessibility(int currentMs, int durationMs) {
        if (position != null) {
            position.setContentDescription("Elapsed time " + clock(currentMs));
        }
        if (remaining != null) {
            remaining.setContentDescription("Remaining time " + clock(Math.max(0, durationMs - currentMs)));
        }
    }

    private void showTrackDetails() {
        if (isFinishing() || isDestroyed()) return;
        String artist = playerArtist.getText().toString();
        String title = playerTitle.getText().toString();
        String source = selected == null ? "No recording loaded"
            : (downloaded != null ? "Downloaded recording" : "Local audio file");
        PcmPlayer player = pcmPlayer;
        int duration = player == null ? selectedDurationMs : player.durationMs();
        String details = (artist.isEmpty() ? "" : artist + "\n\n") + source
            + (duration > 0 ? "\nDuration " + clock(duration) : "")
            + "\n" + status.getText();
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(details)
            .setPositiveButton("Done", null)
            .show();
    }

    private void showAudioOutput() {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout controls = mobile.column();
        controls.setPadding(mobile.dp(22), mobile.dp(4), mobile.dp(22), mobile.dp(12));
        mobile.append(controls, mobile.caption("Media volume", 14, Color.WHITE), 0);
        AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio != null && !audio.isVolumeFixed()) {
            SeekBar volume = new SeekBar(this);
            volume.setContentDescription("Media volume");
            volume.setMax(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            volume.setProgress(audio.getStreamVolume(AudioManager.STREAM_MUSIC));
            volume.setMinimumHeight(mobile.dp(48));
            volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onStartTrackingTouch(SeekBar bar) {}
                @Override public void onStopTrackingTouch(SeekBar bar) {}
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    if (fromUser) audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
                }
            });
            mobile.append(controls, volume, 8);
        } else {
            mobile.append(controls, mobile.caption("Volume is controlled by the output device.",
                14, MobileUi.MUTED), 8);
        }
        new AlertDialog.Builder(this)
            .setTitle("Audio output")
            .setMessage(outputDeviceStatus.getText())
            .setView(controls)
            .setNeutralButton("Audio settings", (dialog, which) -> showSettingsPopup())
            .setPositiveButton("Done", null)
            .show();
    }

    private void showPlayerMenu(View anchor) {
        if (isFinishing() || isDestroyed()) return;
        if (playerMenuPopup != null) {
            try {
                playerMenuPopup.dismiss();
            } catch (IllegalArgumentException ignored) {
            }
            playerMenuPopup = null;
        }
        View target = anchor != null ? anchor : playerMore;
        if (target == null || target.getWindowToken() == null) return;
        LinearLayout card = mobile.row();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(mobile.dp(10), mobile.dp(10), mobile.dp(12), mobile.dp(10));
        card.setBackground(mobile.surface(0xf218151f, 0x33ffffff, 18));
        card.setElevation(mobile.dp(12));

        LinearLayout menuCol = mobile.column();
        PopupWindow popup = new PopupWindow(card, -2, -2, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(mobile.dp(12));
        popup.setOnDismissListener(() -> {
            activeVolumeSlider = null;
            if (playerMenuPopup == popup) playerMenuPopup = null;
        });

        addPlayerMenuItem(menuCol, popup, "Sync timing", true, this::showTimingPopup);
        addPlayerMenuItem(menuCol, popup, "Audio output", true, this::showAudioOutput);
        addPlayerMenuItem(menuCol, popup, "Track details", true, this::showTrackDetails);
        addPlayerMenuItem(menuCol, popup, "Mark sync issue", markIssue != null && markIssue.isEnabled(), this::markSyncIssue);
        addPlayerMenuItem(menuCol, popup, "Open Home", true, () -> mobile.show(Tab.IDENTIFY));
        addPlayerMenuItem(menuCol, popup, "Open Library", true, () -> mobile.show(Tab.LIBRARY));
        addPlayerMenuItem(menuCol, popup, "Settings", true, this::showSettingsPopup);
        card.addView(menuCol, new LinearLayout.LayoutParams(mobile.dp(176), -2));

        AudioManager audioMgr = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audioMgr != null && !audioMgr.isVolumeFixed()) {
            View divider = new View(this);
            divider.setBackgroundColor(0x22ffffff);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(mobile.dp(1), mobile.dp(180));
            divLp.setMarginStart(mobile.dp(8));
            divLp.setMarginEnd(mobile.dp(12));
            card.addView(divider, divLp);

            int maxVol = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int curVol = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC);
            MobileUi.VerticalVolumeSlider slider = mobile.verticalVolumeSlider(
                maxVol, curVol, val -> audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, val, 0));
            activeVolumeSlider = slider;
            card.addView(slider, new LinearLayout.LayoutParams(mobile.dp(44), mobile.dp(180)));
        }

        playerMenuPopup = popup;
        if (target != null && target.getWindowToken() != null) {
            card.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int popW = card.getMeasuredWidth();
            int popH = card.getMeasuredHeight();
            int[] loc = new int[2];
            target.getLocationInWindow(loc);
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            int x = Math.max(mobile.dp(12), Math.min(screenW - popW - mobile.dp(12), loc[0] + target.getWidth() - popW));
            int y = loc[1] + target.getHeight() + mobile.dp(6);
            if (y + popH > screenH - mobile.dp(24)) {
                y = Math.max(mobile.dp(24), loc[1] - popH - mobile.dp(6));
            }
            try {
                popup.showAtLocation(target, Gravity.TOP | Gravity.START, x, y);
            } catch (RuntimeException ignored) {
                playerMenuPopup = null;
            }
        }
    }

    private void addPlayerMenuItem(
        LinearLayout parent,
        PopupWindow popup,
        String label,
        boolean enabled,
        Runnable action
    ) {
        TextView item = new TextView(this);
        item.setText(label);
        item.setTextSize(15f);
        item.setTextColor(enabled ? Color.WHITE : 0x55ffffff);
        item.setPadding(mobile.dp(12), mobile.dp(10), mobile.dp(12), mobile.dp(10));
        item.setBackground(mobile.ripple(0x26ffffff, Color.TRANSPARENT, 10));
        item.setEnabled(enabled);
        item.setOnClickListener(v -> {
            popup.dismiss();
            action.run();
        });
        parent.addView(item, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildLyricsPanel(FrameLayout media) {
        lyricsCard = mobile.column();
        lyricsCard.setPadding(mobile.dp(2), mobile.dp(4), mobile.dp(2), mobile.dp(8));
        lyricsCard.setVisibility(View.GONE);
        media.addView(lyricsCard, new FrameLayout.LayoutParams(-1, -2));

        LinearLayout lyricsTrackBar = mobile.row();
        lyricsTrackBar.setPadding(mobile.dp(4), mobile.dp(4), mobile.dp(4), mobile.dp(6));
        lyricsTrackBar.setBackground(mobile.ripple(0x00000000, Color.TRANSPARENT, 14));
        lyricsTrackBar.setOnClickListener(v -> toggleLyrics());
        FrameLayout miniThumb = new FrameLayout(this);
        miniThumb.setBackground(mobile.surface(0x38ffffff, Color.TRANSPARENT, 8));
        ImageView noteFallback = new ImageView(this);
        noteFallback.setImageDrawable(new MobileUi.ActionDrawable(Action.MUSIC_NOTE, mobile.dp(18)));
        noteFallback.setScaleType(ImageView.ScaleType.CENTER);
        miniThumb.addView(noteFallback, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        miniThumb.setClipToOutline(true);
        lyricsMiniCover = new ImageView(this);
        lyricsMiniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        miniThumb.addView(lyricsMiniCover, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(mobile.dp(42), mobile.dp(42));
        thumbLp.setMarginEnd(mobile.dp(12));
        lyricsTrackBar.addView(miniThumb, thumbLp);

        LinearLayout miniMeta = mobile.column();
        lyricsMiniTitle = mobile.caption(NO_RECORDING, 15, Color.WHITE);
        lyricsMiniTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        lyricsMiniTitle.setMaxLines(1);
        lyricsMiniTitle.setEllipsize(TextUtils.TruncateAt.END);
        lyricsMiniArtist = mobile.caption("", 13, 0xb8ffffff);
        lyricsMiniArtist.setMaxLines(1);
        lyricsMiniArtist.setEllipsize(TextUtils.TruncateAt.END);
        miniMeta.addView(lyricsMiniTitle);
        miniMeta.addView(lyricsMiniArtist);
        lyricsTrackBar.addView(miniMeta, new LinearLayout.LayoutParams(0, -2, 1));

        final MobileUi.ActionButton[] lyricsMoreHolder = new MobileUi.ActionButton[1];
        lyricsMoreHolder[0] = mobile.actionButton(
            "More options", Action.MORE, 18, false, () -> showPlayerMenu(lyricsMoreHolder[0]));
        lyricsMoreHolder[0].setBackground(mobile.ripple(0x26ffffff, Color.TRANSPARENT, 18));
        lyricsTrackBar.addView(lyricsMoreHolder[0], new LinearLayout.LayoutParams(mobile.dp(36), mobile.dp(36)));
        mobile.append(lyricsCard, lyricsTrackBar, 0);

        lyricsPlaybackStatus = mobile.caption("", 13, 0xd8ffffff);
        lyricsPlaybackStatus.setVisibility(View.GONE);
        mobile.append(lyricsCard, lyricsPlaybackStatus, 4);

        LinearLayout headerRow = mobile.row();
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        lyricsHeader = mobile.caption("Lyrics", 12, 0xc8ffffff);
        lyricsHeader.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        lyricsHeader.setOnClickListener(v -> {
            if (devMode) toggleLyricsDiag();
        });
        headerRow.addView(lyricsHeader, new LinearLayout.LayoutParams(0, -2, 1));
        lyricsDiagToggle = mobile.button("Diag", false, this::toggleLyricsDiag);
        lyricsDiagToggle.setTextSize(11);
        lyricsDiagToggle.setBackground(mobile.ripple(0x26ffffff, Color.TRANSPARENT, 14));
        lyricsDiagToggle.setMinimumHeight(mobile.dp(30));
        lyricsDiagToggle.setPadding(mobile.dp(10), mobile.dp(3), mobile.dp(10), mobile.dp(3));
        lyricsDiagToggle.setVisibility(devMode ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams diagLp = new LinearLayout.LayoutParams(-2, -2);
        diagLp.setMarginEnd(mobile.dp(6));
        headerRow.addView(lyricsDiagToggle, diagLp);
        lyricsSubtitleToggle = mobile.button("Original only", false, this::chooseLyricGuide);
        lyricsSubtitleToggle.setTextSize(11);
        lyricsSubtitleToggle.setBackground(mobile.ripple(0x26ffffff, Color.TRANSPARENT, 14));
        lyricsSubtitleToggle.setMinimumHeight(mobile.dp(30));
        lyricsSubtitleToggle.setPadding(mobile.dp(10), mobile.dp(3), mobile.dp(10), mobile.dp(3));
        lyricsSubtitleToggle.setVisibility(View.GONE);
        headerRow.addView(lyricsSubtitleToggle, new LinearLayout.LayoutParams(-2, -2));
        mobile.append(lyricsCard, headerRow, 6);

        lyricsDiagScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int maxH = mobile.dp(170);
                int hMode = View.MeasureSpec.getMode(heightMeasureSpec);
                int hSize = View.MeasureSpec.getSize(heightMeasureSpec);
                int capped = (hMode == View.MeasureSpec.UNSPECIFIED || hSize > maxH)
                    ? View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                    : heightMeasureSpec;
                super.onMeasure(widthMeasureSpec, capped);
            }
        };
        lyricsDiagScroll.setNestedScrollingEnabled(true);
        lyricsDiagScroll.setOnTouchListener((v, event) -> {
            if (v.canScrollVertically(1) || v.canScrollVertically(-1)) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            }
            return false;
        });
        lyricsDiagScroll.setVisibility(View.GONE);
        lyricsDiagView = mobile.caption("", 11, 0xffe4dce6);
        lyricsDiagView.setTypeface(Typeface.MONOSPACE);
        lyricsDiagView.setBackground(mobile.surface(0x66000000, 0x33ffffff, 10));
        lyricsDiagView.setPadding(mobile.dp(10), mobile.dp(7), mobile.dp(10), mobile.dp(7));
        lyricsDiagScroll.addView(lyricsDiagView, new FrameLayout.LayoutParams(-1, -2));
        mobile.append(lyricsCard, lyricsDiagScroll, 6);

        lyricRows = mobile.column();
        mobile.append(lyricsCard, lyricRows, 10);
        lyricsPrev = mobile.caption("", 20, 0x4affffff);
        lyricsCurrent = new LyricSweepView(this);
        lyricsCurrent.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        lyricsSubtitle = mobile.caption("", 16, 0xdcfbe4ec);
        lyricsSubtitle.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        lyricsNext1 = mobile.caption("", 23, 0x80ffffff);
        lyricsNext2 = mobile.caption("", 20, 0x44ffffff);
        for (TextView line : new TextView[] {lyricsPrev, lyricsCurrent, lyricsSubtitle, lyricsNext1, lyricsNext2}) {
            if (line != lyricsCurrent) {
                line.setTypeface(Typeface.DEFAULT, line == lyricsSubtitle ? Typeface.NORMAL : Typeface.BOLD);
                int maxLines = line == lyricsSubtitle ? 4 : (line == lyricsNext1 ? 3 : 2);
                line.setMaxLines(maxLines);
                line.setEllipsize(TextUtils.TruncateAt.END);
            }
            line.setVisibility(View.GONE);
            int topGap = line == lyricsPrev ? 0 : (line == lyricsSubtitle ? 5 : (line == lyricsNext2 ? 10 : 16));
            mobile.append(lyricRows, line, topGap);
        }
        lyricsPlain = mobile.caption("", 19, Color.WHITE);
        lyricsPlainScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int limit = mobile.dp(245);
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                    limit = Math.min(limit, MeasureSpec.getSize(heightSpec));
                }
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        lyricsPlainScroll.setNestedScrollingEnabled(true);
        lyricsPlainScroll.setVisibility(View.GONE);
        lyricsPlainScroll.addView(lyricsPlain);
        mobile.append(lyricsCard, lyricsPlainScroll, 10);
    }

    private void buildLibraryScreen() {
        LinearLayout content = mobile.screen(Tab.LIBRARY, "Library");

        librarySearchField = mobile.textField(
            true, "Search past songs, uploads, playlists…", MobileUi.PANEL);
        librarySearchField.input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                librarySearchQuery = s == null ? "" : s.toString();
                refreshLibraryScreen();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        librarySearchField.input.setOnEditorActionListener((view, id, event) -> {
            android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            view.clearFocus();
            return true;
        });
        mobile.append(content, librarySearchField.box, 14);

        LinearLayout playlistsHeader = mobile.row();
        playlistsHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView playlistsHeading = mobile.caption("Playlists", 20, Color.WHITE);
        playlistsHeading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        playlistsHeading.setLetterSpacing(-0.02f);
        playlistsHeader.addView(playlistsHeading, new LinearLayout.LayoutParams(0, -2, 1));
        Button newPlaylistBtn = mobile.button("+ New playlist", false, this::promptCreatePlaylist);
        styleLibraryHeaderPill(newPlaylistBtn);
        playlistsHeader.addView(newPlaylistBtn, new LinearLayout.LayoutParams(-2, -2));
        mobile.append(content, playlistsHeader, 18);

        LinearLayout playlistsPanel = mobile.panel();
        libraryPlaylistsContainer = mobile.column();
        mobile.append(playlistsPanel, libraryPlaylistsContainer, 0);
        mobile.append(content, playlistsPanel, 8);

        LinearLayout uploadsHeader = mobile.row();
        uploadsHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView uploadsHeading = mobile.caption("Uploaded songs", 20, Color.WHITE);
        uploadsHeading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        uploadsHeading.setLetterSpacing(-0.02f);
        uploadsHeader.addView(uploadsHeading, new LinearLayout.LayoutParams(0, -2, 1));
        choose = mobile.button("+ Upload audio", false, this::pickAudio);
        styleLibraryHeaderPill(choose);
        uploadsHeader.addView(choose, new LinearLayout.LayoutParams(-2, -2));
        mobile.append(content, uploadsHeader, 20);

        LinearLayout uploadsPanel = mobile.panel();
        libraryUploadsContainer = mobile.column();
        mobile.append(uploadsPanel, libraryUploadsContainer, 0);
        mobile.append(content, uploadsPanel, 8);

        LinearLayout historyHeader = mobile.row();
        historyHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView historyHeading = mobile.caption("Past songs played", 20, Color.WHITE);
        historyHeading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        historyHeading.setLetterSpacing(-0.02f);
        historyHeader.addView(historyHeading, new LinearLayout.LayoutParams(0, -2, 1));
        Button clearHistoryBtn = mobile.button("Clear", false, this::confirmClearHistory);
        styleLibraryHeaderPill(clearHistoryBtn);
        historyHeader.addView(clearHistoryBtn, new LinearLayout.LayoutParams(-2, -2));
        mobile.append(content, historyHeader, 20);

        LinearLayout historyPanel = mobile.panel();
        libraryHistoryContainer = mobile.column();
        mobile.append(historyPanel, libraryHistoryContainer, 0);
        mobile.append(content, historyPanel, 8);
    }

    private void styleLibraryHeaderPill(Button btn) {
        btn.setTextSize(12);
        btn.setTextColor(MobileUi.ACCENT);
        btn.setBackground(mobile.ripple(0x24ff375f, Color.TRANSPARENT, 18));
        btn.setMinHeight(mobile.dp(34));
        btn.setMinimumHeight(mobile.dp(34));
        btn.setPadding(mobile.dp(14), mobile.dp(4), mobile.dp(14), mobile.dp(4));
    }

    private void buildSettingsPopupContent() {
        settingsPopupScroll = new ScrollView(this);
        settingsPopupScroll.setBackgroundColor(MobileUi.BACKGROUND);
        LinearLayout content = mobile.column();
        content.setPadding(mobile.dp(18), mobile.dp(12), mobile.dp(18), mobile.dp(16));
        settingsPopupScroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        mobile.section(content, "Audio output", 6);
        LinearLayout audio = mobile.panel();
        outputDeviceStatus = mobile.caption("Output: detecting route…", 14, MobileUi.MUTED);
        mobile.append(audio, outputDeviceStatus, 0);
        audioModeButton = mobile.button("Sound profile: " + activeAudioMode.label, false, this::showAudioModeDialog);
        channelModeButton = mobile.button("Output channels: " + activeChannelRouting.label, false,
            this::showChannelRoutingDialog);
        hqModeButton = mobile.toggleSwitch("Best audio quality", hqModeEnabled, this::setHqMode);
        cleanModeButton = mobile.toggleSwitch("Clean mode (only clean versions)", cleanModeEnabled, this::setCleanMode);
        TextView cleanHint = mobile.caption(
            "Download, sync, and display only clean (non-explicit) versions when available.",
            12, MobileUi.MUTED);
        fastModeSettingsButton = mobile.toggleSwitch("Fast concert mode", fastModeEnabled, this::setFastMode);
        TextView fastHint = mobile.caption(
            "Rapid 15–20s sync, continuous background song-change detection, faster timing realignment, and smart concert bass filtering.",
            12, MobileUi.MUTED);
        cacheRecentSongsButton = mobile.toggleSwitch("Cache last 3 synced songs", cacheRecentSongsEnabled,
            this::setCacheRecentSongs);
        TextView cacheHint = mobile.caption(
            "Caches the last 3 matched songs internally for instant re-sync (not playable directly).",
            12, MobileUi.MUTED);
        mobile.append(audio, audioModeButton, 10);
        mobile.append(audio, channelModeButton, 8);
        mobile.append(audio, hqModeButton, 8);
        mobile.append(audio, cleanModeButton, 8);
        mobile.append(audio, cleanHint, 4);
        mobile.append(audio, fastModeSettingsButton, 8);
        mobile.append(audio, fastHint, 4);
        mobile.append(audio, cacheRecentSongsButton, 8);
        mobile.append(audio, cacheHint, 4);
        mobile.append(content, audio, 8);

        mobile.section(content, "Calibration", 16);
        LinearLayout calibration = mobile.panel();
        mobile.append(calibration, mobile.caption("Calibrate in a quiet room when using the phone's built-in speaker.",
            14, MobileUi.MUTED), 0);
        calibrateSpeaker = mobile.button("Calibrate speaker", false, this::onCalibrateSpeaker);
        resetDeviceCalButton = mobile.button("Reset device calibration", false, this::resetDeviceCalibration);
        mobile.append(calibration, calibrateSpeaker, 10);
        mobile.append(calibration, resetDeviceCalButton, 8);
        settingsStatus = mobile.caption("", 14, MobileUi.MUTED);
        settingsStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        settingsStatus.setVisibility(View.GONE);
        mobile.append(calibration, settingsStatus, 8);
        mobile.append(content, calibration, 8);

        mobile.section(content, "Diagnostics", 16);
        LinearLayout diagnostics = mobile.panel();
        exportLog = mobile.button("Export sync log", false, this::pickLogDestination);
        exportLog.setEnabled(hasExportableLogs());
        devToggle = mobile.toggleSwitch("Developer mode", devMode, this::setDevMode);
        devClear = mobile.button("Clear logs", false, this::clearDevLogs);
        mobile.append(diagnostics, exportLog, 0);
        mobile.append(diagnostics, devToggle, 8);
        mobile.append(diagnostics, devClear, 8);
        settingsLogStatus = mobile.caption("", 14, MobileUi.MUTED);
        settingsLogStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        settingsLogStatus.setVisibility(View.GONE);
        mobile.append(diagnostics, settingsLogStatus, 8);
        devPanel = mobile.caption("Developer mode logs will appear here while syncing.", 12, MobileUi.MUTED);
        devPanel.setTypeface(Typeface.MONOSPACE);
        mobile.append(diagnostics, devPanel, 10);
        mobile.append(content, diagnostics, 8);

        mobile.append(content, mobile.caption("songone " + versionName, 12, MobileUi.MUTED), 14);
        status.addTextChangedListener(textWatcher(this::refreshUiStatus));
    }

    private void showSettingsPopup() {
        if (isDestroyed() || isFinishing()) return;
        refreshOutputDeviceStatus();
        refreshCalibrateButton();
        refreshDevUi();
        if (exportLog != null) exportLog.setEnabled(session == null && hasExportableLogs());
        if (settingsDialog != null && settingsDialog.isShowing()) return;
        if (settingsPopupScroll.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) settingsPopupScroll.getParent()).removeView(settingsPopupScroll);
        }
        settingsDialog = new AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(settingsPopupScroll)
            .setPositiveButton("Done", null)
            .create();
        settingsDialog.show();
    }

    private static TextWatcher textWatcher(Runnable onChange) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                onChange.run();
            }
            @Override public void afterTextChanged(Editable editable) {}
        };
    }

    private void refreshUiStatus() {
        Session active = session;
        CharSequence message = status.getText();
        String title = trackLabel;
        String artist = "";
        String albumLine = "";
        if (selected != null && downloaded == null && title.equals(selectedRecordingName)) {
            if (!selectedTitle.isEmpty()) title = selectedTitle;
            artist = selectedArtist;
            albumLine = selectedAlbum;
        } else if (foundTrack != null && title.equals(foundTrack.displayName())) {
            title = foundTrack.title;
            artist = foundTrack.artist;
            albumLine = foundTrack.albumAndYear();
        }
        setTextIfChanged(playerTitle, title);
        setTextIfChanged(playerArtist, artist);
        playerArtist.setVisibility(artist.isEmpty() ? View.GONE : View.VISIBLE);
        setTextIfChanged(playerAlbum, albumLine);
        playerAlbum.setVisibility(albumLine.isEmpty() ? View.GONE : View.VISIBLE);
        if (lyricsMiniTitle != null) setTextIfChanged(lyricsMiniTitle, title);
        if (lyricsMiniArtist != null) {
            setTextIfChanged(lyricsMiniArtist, artist);
            lyricsMiniArtist.setVisibility(artist.isEmpty() ? View.GONE : View.VISIBLE);
        }
        setTextIfChanged(identifyStatus, message);
        setTextIfChanged(lyricsPlaybackStatus, message);
        lyricsPlaybackStatus.setVisibility(TextUtils.equals(message, PLAYER_IDLE) ? View.GONE : View.VISIBLE);
        homeActivity.setVisibility(TextUtils.equals(message, PLAYER_IDLE)
            && onlineResult.getVisibility() != View.VISIBLE ? View.GONE : View.VISIBLE);
        homeFile.setEnabled(active == null);
        songSearch.setEnabled(!calibrating);
        if (calibrating) showCalibrationStatus(message);
        boolean lookingUp = active != null && active.file == null && !calibrating;
        if (statusDot != null) {
            if (active == null || calibrating) {
                statusDot.setVisibility(View.GONE);
            } else {
                int dotColor = lookingUp ? MobileUi.ACCENT
                    : (active.matching && !active.uncertain && !active.sourcePaused ? 0xff30d158 : 0xffffd60a);
                statusDot.setBackground(mobile.surface(dotColor, Color.TRANSPARENT, 4));
                statusDot.setVisibility(View.VISIBLE);
            }
        }
        boolean canAdjustTiming = selected != null && !lookingUp && !calibrating;
        earlier.setEnabled(canAdjustTiming);
        later.setEnabled(canAdjustTiming);
        timing.setEnabled(canAdjustTiming);
        if (progress != null) {
            progress.setEnabled(false);
        }
        if (active != null) {
            listen.setAction("Stop sync", Action.STOP);
        } else {
            listen.setAction("Listen", Action.PLAY);
        }
        playerLookup.setVisibility(lookingUp && active.discoveredTrack != null ? View.VISIBLE : View.GONE);
        String identifyAction = lookingUp ? online.getText().toString()
            : (active != null && active.file != null ? "Identify another song" : "Identify & sync");
        playerIdentify.setAction(identifyAction, lookingUp ? Action.STOP : Action.IDENTIFY);
        playerIdentify.setEnabled(!calibrating);
        identifyArtwork.setActive(lookingUp && mobile.currentTab() == Tab.IDENTIFY);
        mobile.updateMini(selected != null || lookingUp,
            lookingUp && title.equals(NO_RECORDING) ? "Identifying audio" : title,
            artist.isEmpty() ? message : artist);
        mobile.updateMiniPlayState(selected != null || lookingUp, active != null);
        mobile.updateMiniSync(false, false);
        mobile.setPlayerPlaying(active != null && !calibrating
            && (lookingUp || (started && !active.paused && !active.sourcePaused)));
        if (active != null && !calibrating) {
            String notifTitle = (title == null || title.equals(NO_RECORDING)) ? "songone" : title;
            String notifStatus = message == null ? "" : message.toString();
            if (!notifTitle.equals(lastNotifTitle) || !notifStatus.equals(lastNotifStatus)) {
                lastNotifTitle = notifTitle;
                lastNotifStatus = notifStatus;
                PlaybackKeepAliveService.updateNotification(this, notifTitle, notifStatus);
            }
        }
        updateKeepScreenOn();
        announceStatusTransition(message);
    }

    private void updateKeepScreenOn() {
        if (session != null || started) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void announceStatusTransition(CharSequence rawMessage) {
        if (rawMessage == null) return;
        String text = rawMessage.toString().trim();
        if (text.isEmpty() || text.equals(PLAYER_IDLE)) return;
        String key = text
            .replaceAll("\\(\\d+s\\)…?", "")
            .replaceAll("at \\d+s…?", "")
            .replaceAll("\\([+\\-−]?\\d+\\s*ms[^)]*\\)", "")
            .trim();
        if (key.equals(lastAnnouncedStatusKey)) return;
        lastAnnouncedStatusKey = key;
        mobile.announceStatus(text);
    }

    private void showCalibrationStatus(CharSequence message) {
        setTextIfChanged(settingsStatus, message);
        settingsStatus.setVisibility(View.VISIBLE);
    }

    private void showRecording(Uri file, String title) {
        selected = file;
        selectedRecordingName = title;
        selectedCover = null;
        selectedTitle = "";
        selectedArtist = "";
        selectedAlbum = "";
        selectedDurationMs = 0;
        showTrackLabel(title);
    }

    private void showTrackLabel(String title) {
        trackLabel = title;
        refreshPlayerArtwork();
        refreshUiStatus();
    }

    private void refreshPlayerArtwork() {
        Bitmap cover = null;
        if (selected != null && downloaded == null && trackLabel.equals(selectedRecordingName)) {
            cover = selectedCover;
        } else if (foundTrack != null && foundTrack.artwork != null && foundTrack.artwork.equals(onlineCoverUri)
            && trackLabel.equals(foundTrack.displayName())) {
            cover = onlineCover;
        }
        mobile.setNowPlayingCover(cover);
        if (lyricsMiniCover != null) lyricsMiniCover.setImageBitmap(cover);
    }

    private void syncPlayerVolumeBar() {
        MobileUi.VerticalVolumeSlider slider = activeVolumeSlider;
        if (slider == null || slider.isDragging()) return;
        AudioManager audioMgr = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audioMgr == null || audioMgr.isVolumeFixed()) return;
        int max = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC);
        slider.setVolume(max, cur);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
            || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            ui.post(this::syncPlayerVolumeBar);
        }
        return super.dispatchKeyEvent(event);
    }

    private void fetchOnlineCover(URI artwork) {
        if (artwork == null || artwork.equals(onlineCoverUri)) return;
        onlineCoverUri = artwork;
        onlineCover = null;
        refreshPlayerArtwork();
        Thread fetch = new Thread(() -> {
            Bitmap cover = null;
            try {
                cover = readCover(OnlineService.loadArtwork(artwork));
            } catch (IOException | RuntimeException ignored) {
                // Artwork is optional and does not affect recognition or playback.
            }
            Bitmap result = cover;
            ui.post(() -> {
                if (!isDestroyed() && artwork.equals(onlineCoverUri)) {
                    onlineCover = result;
                    refreshPlayerArtwork();
                }
            });
        }, "song-sync artwork");
        fetch.setDaemon(true);
        fetch.start();
    }

    private void restoreSelectedRecording() {
        if (selected == null || trackLabel.equals(selectedRecordingName)) return;
        showTrackLabel(selectedRecordingName);
        progress.setProgress(0);
        resetDisplayedTime();
        status.setText("Play this recording nearby, then tap Listen.");
        if (downloaded == null) fetchLyricsForLocalUri(selected, selectedRecordingName);
    }

    private static void setTextIfChanged(TextView view, CharSequence message) {
        if (!TextUtils.equals(view.getText(), message)) view.setText(message);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(UI_TAB, mobile.navigationTab().name());
        songSearch.save(state);
    }

    @Override
    public void onBackPressed() {
        if (mobile.currentTab() == Tab.PLAYER) {
            if (lyricsVisible) toggleLyrics();
            else mobile.dismissPlayer();
        } else if (mobile.currentTab() == Tab.IDENTIFY) {
            if (songSearch.handleBack()) return;
            if (session != null && !calibrating) moveTaskToBack(true);
            else super.onBackPressed();
        } else mobile.show(Tab.IDENTIFY);
    }

    private int displayedSecond = -1;
    private int displayedDuration = -1;
    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            PcmPlayer activePlayer = pcmPlayer;
            Session active = session;
            if (started && activePlayer != null) {
                int current = activePlayer.positionMs();
                int duration = activePlayer.durationMs();
                if (progress.getMax() != duration) progress.setMax(duration);
                if (progress.getProgress() != current) {
                    boolean animate = mobile.currentTab() == Tab.PLAYER && mobile.motionEnabled()
                        && current >= progress.getProgress() && current - progress.getProgress() <= 420;
                    progress.setProgress(current, animate);
                }
                mobile.updateMiniProgress(current, duration);
                int currentSecond = current / 1000;
                int durationSecond = duration / 1000;
                if (displayedSecond != currentSecond || displayedDuration != durationSecond) {
                    displayedSecond = currentSecond;
                    displayedDuration = durationSecond;
                    position.setText(clock(current));
                    remaining.setText("−" + clock(Math.max(0, duration - current)));
                    updateTimeAccessibility(current, duration);
                }
                if (active != null && active.matching && !active.uncertain
                    && !active.paused && !active.sourcePaused && !active.liveLinkOpened
                    && active.syncTracker.state == PlaybackTiming.SyncState.SYNCED
                    && active.syncTracker.lastVerifiedAtNs > 0L
                    && Math.abs(activePlayer.currentSpeed - 1.0f) <= 0.001f) {
                    setTextIfChanged(status, syncStatusText(active, activePlayer, false));
                }
            } else {
                mobile.updateMiniProgress(0, 100);
            }
            if (mobile.currentTab() == Tab.PLAYER) {
                syncPlayerVolumeBar();
            }
            if (devMode && active != null) {
                refreshDevUi();
            }
            if (lyricsVisible && mobile.currentTab() == Tab.PLAYER) {
                renderLyricsNow();
            }
            boolean showingVisualizer = mobile.setVisualizerActive(!lyricsVisible && !calibrating
                && (active != null || (started && activePlayer != null)));
            if (showingVisualizer) {
                refreshAudioVisualizer(active, activePlayer);
            }
            identifyArtwork.setActive(session != null && session.file == null && !calibrating
                && mobile.currentTab() == Tab.IDENTIFY);
            int nextDelayMs = (mobile.currentTab() == Tab.PLAYER && (showingVisualizer || (lyricsVisible && activeLyrics != null && activeLyrics.hasSynced())))
                ? 55
                : 250;
            ui.postDelayed(this, nextDelayMs);
        }
    };

    private void refreshAudioVisualizer(Session active, PcmPlayer activePlayer) {
        long now = System.nanoTime();
        boolean useOutput = started && activePlayer != null && (active == null || !active.sourcePaused);
        boolean hasSamples = false;
        if (useOutput && now - activePlayer.outputVizAtNs <= 250_000_000L) {
            synchronized (activePlayer.outputVizSamples) {
                System.arraycopy(activePlayer.outputVizSamples, 0, vizInputScratch, 0, vizInputScratch.length);
            }
            hasSamples = true;
        } else if (active != null && now - active.micVizAtNs <= 350_000_000L) {
            synchronized (active.micVizSamples) {
                System.arraycopy(active.micVizSamples, 0, vizInputScratch, 0, vizInputScratch.length);
            }
            hasSamples = true;
        }
        if (!hasSamples) {
            Arrays.fill(vizSpectrum, 0f);
            Arrays.fill(vizWave, 0f);
            mobile.updateVisualizer(vizSpectrum, vizWave, 0f);
            return;
        }
        if (!vizTrigInitialized) {
            vizTrigInitialized = true;
            for (int n = 0; n < vizWindow.length; n++) {
                vizWindow[n] = 0.5f - 0.5f * (float) Math.cos(2.0 * Math.PI * n / (vizWindow.length - 1));
            }
            for (int b = 0; b < 28; b++) {
                double k = 1.0 + Math.pow(1.135, b) * 0.9;
                double w = 2.0 * Math.PI * k / 128.0;
                for (int n = 0; n < 128; n++) {
                    vizCosCache[b * 128 + n] = (float) Math.cos(w * n);
                    vizSinCache[b * 128 + n] = (float) Math.sin(w * n);
                }
            }
        }
        double sumSq = 0.0;
        for (int i = 0; i < vizInputScratch.length; i++) {
            float s = vizInputScratch[i];
            sumSq += (double) s * s;
        }
        double rms = Math.sqrt(sumSq / vizInputScratch.length);
        float energy = (float) Math.max(0.0, Math.min(1.0, (Math.log10(Math.max(rms, 1e-6)) + 3.4) / 2.6));
        for (int i = 0; i < 64; i++) {
            int srcIdx = i * 4;
            float avg = (vizInputScratch[srcIdx] + vizInputScratch[srcIdx + 1]
                + vizInputScratch[srcIdx + 2] + vizInputScratch[srcIdx + 3]) * 0.25f;
            float boosted = avg * (2.6f + energy * 1.4f);
            vizWave[i] = Math.max(-1f, Math.min(1f, boosted));
        }
        int base = bWindowOffset();
        for (int b = 0; b < 28; b++) {
            double re = 0.0;
            double im = 0.0;
            int row = b * 128;
            for (int n = 0; n < 128; n++) {
                float sample = vizInputScratch[base + n] * vizWindow[n];
                re += sample * vizCosCache[row + n];
                im += sample * vizSinCache[row + n];
            }
            double mag = Math.sqrt(re * re + im * im) / 48.0;
            double norm = Math.max(0.0, Math.min(1.0, (Math.log10(Math.max(mag, 1e-5)) + 3.3) / 2.5));
            vizSpectrum[b] = (float) norm;
        }
        mobile.updateVisualizer(vizSpectrum, vizWave, energy);
    }

    private static int bWindowOffset() {
        return 128;
    }

    private void chooseLyricGuide() {
        PopupMenu menu = new PopupMenu(this, lyricsSubtitleToggle);
        if (canRead) menu.getMenu().add(1, PRONUNCIATION, 0, "Pronunciation");
        if (canTranslate) menu.getMenu().add(1, TRANSLATION, 1, "English translation");
        menu.getMenu().add(1, ORIGINAL, 2, "Original only");
        menu.getMenu().setGroupCheckable(1, true, true);
        menu.getMenu().findItem(activeGuide).setChecked(true);
        menu.setOnMenuItemClickListener(item -> {
            preferredGuide = item.getItemId();
            prefs().edit().putInt("lyric_guide", preferredGuide).apply();
            updateGuideChoice();
            renderLyricsNow();
            return true;
        });
        menu.show();
    }

    private void updateLyricGuides(LyricsService.Lyrics lyrics, LyricsService.Translation translation) {
        if (lyrics == guideLyrics && translation == guideTranslation) return;
        if (lyrics != guideLyrics) {
            canRead = false;
            if (lyrics != null && !lyrics.instrumental) {
                if (lyrics.hasSynced()) {
                    for (LyricsService.Line line : lyrics.synced) {
                        if (!readings.of(line.text).isEmpty()) { canRead = true; break; }
                    }
                } else {
                    for (String line : lyrics.plain.split("\\n")) {
                        if (!readings.of(line).isEmpty()) { canRead = true; break; }
                    }
                }
            }
        }
        guideLyrics = lyrics;
        guideTranslation = translation;
        canTranslate = lyrics != null && translation != null && (lyrics.hasSynced()
            ? !translation.syncedLines.isEmpty() : !translation.plainText.isEmpty() || !translation.plainTranslatedLines.isEmpty());
        updateGuideChoice();
    }

    private void updateGuideChoice() {
        activeGuide = preferredGuide;
        if (activeGuide == PRONUNCIATION && !canRead) activeGuide = canTranslate ? TRANSLATION : ORIGINAL;
        if (activeGuide == TRANSLATION && !canTranslate) activeGuide = canRead ? PRONUNCIATION : ORIGINAL;
        String label = activeGuide == PRONUNCIATION ? "Pronunciation" : activeGuide == TRANSLATION ? "English translation" : "Original only";
        lyricsSubtitleToggle.setText(label + " ▾");
        lyricsSubtitleToggle.setContentDescription("Lyric guide, " + label + ". Change guide");
        lyricsSubtitleToggle.setVisibility(canRead || canTranslate ? View.VISIBLE : View.GONE);
    }

    private void resetDisplayedTime() {
        displayedSecond = -1;
        displayedDuration = -1;
        int totalMs = trackLabel.equals(selectedRecordingName) ? selectedDurationMs : 0;
        position.setText("0:00");
        remaining.setText("−" + clock(totalMs));
        updateTimeAccessibility(0, totalMs);
    }

    private void toggleLyrics() {
        setLyricsVisible(!lyricsVisible);
        if (!lyricsVisible) mobile.returnToPlayerTop();
    }

    private void setLyricsVisible(boolean visible) {
        if (lyricsVisible == visible) return;
        lyricsVisible = visible;
        if (!visible) clearLyricCue();
        lyricsCard.setVisibility(lyricsVisible ? View.VISIBLE : View.GONE);
        playerArtSpace.setVisibility(lyricsVisible ? View.GONE : View.VISIBLE);
        playerTrackDetails.setVisibility(visible ? View.GONE : View.VISIBLE);
        mobile.setPlayerDragAreas(visible ? lyricRows : playerArtSpace, (View) playerTitle.getParent());
        if (!visible) { lyricClockSession = null; lastLyricPosition = -1; }
        mobile.setLyricsShowing(lyricsVisible);
        if (lyricsToggle != null) {
            lyricsToggle.setText(lyricsVisible ? "Hide lyrics" : "Lyrics");
            mobile.stylePlayerButton(lyricsToggle, lyricsVisible, false);
        }
        if (lyricsVisible) {
            mobile.enter(lyricsCard, 8, 210);
            if (activeLyrics == null && !"loading".equals(lyricsStatusText)) {
                if (selected != null && downloaded == null
                    && trackLabel.equals(selectedRecordingName)) {
                    fetchLyricsForLocalUri(selected, selectedRecordingName);
                } else if (foundTrack != null) {
                    fetchLyricsAsync(
                        "track:" + foundTrack.key + ":" + foundTrack.title,
                        foundTrack.title, foundTrack.artist, foundTrack.album, 0, foundTrack.fallbackLyrics);
                }
            }
            renderLyricsNow();
            mobile.revealPlayerControl(lyricsHeader);
        }
    }

    private void fetchLyricsAsync(
        String requestKey, String title, String artist, int durationSec, String fallbackPlain
    ) {
        fetchLyricsAsync(requestKey, title, artist, "", durationSec, fallbackPlain);
    }

    private void fetchLyricsAsync(
        String requestKey, String title, String artist, String album, int durationSec, String fallbackPlain
    ) {
        if (title == null || title.trim().isEmpty()) return;
        if (requestKey != null && requestKey.equals(lyricsRequestKey)) return;
        lyricsRequestKey = requestKey;
        lyricsRequestDurationSec = durationSec;
        if (requestKey == null || !requestKey.contains(":studio")) {
            lyricsStudioRefetchKey = "";
        }
        activeLyrics = null;
        rawFetchedLyrics = null;
        activeLyricsTranslation = null;
        activeLyricsAltIndex = 0;
        lyricsAutoShiftMs = 0;
        lyricsAutoShiftSessionId = -1L;
        lyricsAutoShiftTarget = null;
        lastLoggedLyricIdx = Integer.MIN_VALUE;
        lastLoggedLyricEffPosMs = Integer.MIN_VALUE;
        lastLoggedLyricAtNs = 0L;
        lastLoggedLyricReqKey = "";
        lyricBackwardJumps = 0;
        lastLyricBackwardDesc = "";
        lyricsStatusText = "loading";
        ui.post(this::renderLyricsNow);
        Thread t = new Thread(() -> {
            boolean clean = cleanModeEnabled;
            LyricsService.FetchResult result = LyricsService.fetchDetailed(
                title, artist, album, durationSec, fallbackPlain, () -> requestKey.equals(lyricsRequestKey), clean);
            LyricsService.Lyrics fetched = result.lyrics;
            if (!requestKey.equals(lyricsRequestKey)) return;

            Session active = session;
            AudioInput.Decoded decoded = active == null ? null : active.decoded;
            if (fetched != null && durationSec <= 0 && decoded != null
                && !fetched.instrumental && (requestKey == null || !requestKey.contains(":studio"))) {
                int effDurMs = decoded.durationMs();
                if (active.hasPreVerifiedIntroShift && Math.abs(active.preVerifiedIntroShiftMs) >= 1500) {
                    effDurMs = Math.max(0, effDurMs + active.preVerifiedIntroShiftMs);
                }
                int realDurSec = Math.max(0, (int) Math.round(effDurMs / 1000.0));
                if (realDurSec > 0 && (fetched.durationSec <= 0 || Math.abs(fetched.durationSec - realDurSec) > 4)) {
                    String studioKey = requestKey + ":studio" + realDurSec;
                    ui.post(() -> {
                        if (requestKey.equals(lyricsRequestKey)) {
                            fetchLyricsAsync(studioKey, title, artist, album, realDurSec, fallbackPlain);
                        }
                    });
                    return;
                }
            }

            rawFetchedLyrics = fetched;
            LyricsService.Lyrics aligned = alignLyricsIfAudioReady(active, fetched);
            logLyricsLoaded(requestKey, title, artist, durationSec, aligned);
            ui.post(() -> {
                if (!requestKey.equals(lyricsRequestKey)) return;
                activeLyrics = aligned;
                lyricsStatusText = aligned != null ? "ready" : (result.scriptMismatch ? "mismatch" : "none");
                renderLyricsNow();
            });
            if (aligned != null && LyricsService.shouldOfferEnglishSubtitles(aligned)
                && requestKey.equals(lyricsRequestKey)) {
                try {
                    LyricsService.Translation translated = LyricsService.translateToEnglish(
                        aligned, () -> requestKey.equals(lyricsRequestKey) && (activeLyrics == null || activeLyrics == aligned));
                    if (translated != null) {
                        ui.post(() -> {
                            if (!requestKey.equals(lyricsRequestKey) || activeLyrics != aligned) return;
                            activeLyricsTranslation = translated;
                            renderLyricsNow();
                        });
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }
        }, "song-sync lyrics");
        t.setDaemon(true);
        t.start();
    }

    private void fetchLyricsForLocalUri(Uri file, String displayName) {
        String key = "local:" + file;
        lyricsRequestKey = key;
        lyricsRequestDurationSec = -1;
        lyricsStudioRefetchKey = "";
        activeLyrics = null;
        rawFetchedLyrics = null;
        activeLyricsTranslation = null;
        activeLyricsAltIndex = 0;
        lyricsAutoShiftMs = 0;
        lyricsAutoShiftSessionId = -1L;
        lyricsAutoShiftTarget = null;
        lastLoggedLyricIdx = Integer.MIN_VALUE;
        lastLoggedLyricEffPosMs = Integer.MIN_VALUE;
        lastLoggedLyricAtNs = 0L;
        lastLoggedLyricReqKey = "";
        lyricBackwardJumps = 0;
        lastLyricBackwardDesc = "";
        lyricsStatusText = "loading";
        ui.post(this::renderLyricsNow);
        Thread t = new Thread(() -> {
            String metaTitle = "";
            String metaArtist = "";
            String metaAlbum = "";
            String metaYear = "";
            int durationSec = 0;
            int durationMs = 0;
            Bitmap cover = null;
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(this, file);
                cover = readCover(retriever.getEmbeddedPicture());
                String tVal = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                String aVal = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                String albVal = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
                String yVal = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR);
                String dVal = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (tVal != null) metaTitle = tVal.trim();
                if (aVal != null) metaArtist = aVal.trim();
                if (albVal != null) metaAlbum = albVal.trim();
                if (yVal != null) metaYear = yVal.trim();
                if (dVal != null) {
                    durationMs = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, Long.parseLong(dVal)));
                    durationSec = (int) Math.round(durationMs / 1000.0);
                }
            } catch (RuntimeException ignored) {
            } finally {
                try {
                    retriever.release();
                } catch (Exception ignored) {
                }
            }
            if (metaTitle.isEmpty()) {
                String[] parsed = LyricsService.parseTitleArtistFromFilename(displayName);
                metaTitle = parsed[0];
                if (metaArtist.isEmpty()) metaArtist = parsed[1];
            }
            if (!key.equals(lyricsRequestKey)) return;
            lyricsRequestDurationSec = durationSec;
            Bitmap recordingCover = cover;
            String recordingTitle = metaTitle;
            String recordingArtist = metaArtist;
            String recordingAlbum = !metaAlbum.isEmpty() && !metaYear.isEmpty() && !metaAlbum.contains(metaYear)
                ? metaAlbum + " · " + metaYear
                : (!metaAlbum.isEmpty() ? metaAlbum : metaYear);
            String plainAlbum = metaAlbum;
            int recordingDuration = durationMs;
            ui.post(() -> {
                if (!isDestroyed() && file.equals(selected) && key.equals(lyricsRequestKey)) {
                    selectedCover = recordingCover;
                    selectedTitle = recordingTitle;
                    selectedArtist = recordingArtist;
                    selectedAlbum = recordingAlbum;
                    selectedDurationMs = recordingDuration;
                    if (!started && trackLabel.equals(selectedRecordingName)) resetDisplayedTime();
                    refreshPlayerArtwork();
                    refreshUiStatus();
                }
            });
            LyricsService.FetchResult result = LyricsService.fetchDetailed(
                metaTitle, metaArtist, plainAlbum, durationSec, "", () -> key.equals(lyricsRequestKey), cleanModeEnabled);
            LyricsService.Lyrics fetched = result.lyrics;
            if (!key.equals(lyricsRequestKey)) return;
            rawFetchedLyrics = fetched;
            Session active = session;
            LyricsService.Lyrics aligned = (active != null && file.equals(active.file))
                ? alignLyricsIfAudioReady(active, fetched)
                : fetched;
            logLyricsLoaded(key, metaTitle, metaArtist, durationSec, aligned);
            ui.post(() -> {
                if (!key.equals(lyricsRequestKey)) return;
                activeLyrics = aligned;
                lyricsStatusText = aligned != null ? "ready" : (result.scriptMismatch ? "mismatch" : "none");
                renderLyricsNow();
            });
            if (aligned != null && LyricsService.shouldOfferEnglishSubtitles(aligned)
                && key.equals(lyricsRequestKey)) {
                try {
                    LyricsService.Translation translated = LyricsService.translateToEnglish(
                        aligned, () -> key.equals(lyricsRequestKey) && (activeLyrics == null || activeLyrics == aligned));
                    if (translated != null) {
                        ui.post(() -> {
                            if (!key.equals(lyricsRequestKey) || activeLyrics != aligned) return;
                            activeLyricsTranslation = translated;
                            renderLyricsNow();
                        });
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }
        }, "song-sync local lyrics");
        t.setDaemon(true);
        t.start();
    }

    private LyricAligner.VocalFeatures ensureVocalFeatures(Session active) {
        if (active == null) return null;
        LyricAligner.VocalFeatures existing = active.vocalFeatures;
        if (existing != null) return existing;
        AudioInput.Decoded dec = active.decoded;
        if (dec == null) dec = active.preDecoded;
        if (dec == null) return null;
        synchronized (active.vocalFeaturesLock) {
            if (active.vocalFeatures == null) {
                active.vocalFeatures = LyricAligner.extractFeatures(dec);
            }
            return active.vocalFeatures;
        }
    }

    private static Integer computeShazamAudioHintMs(Session active) {
        if (active != null && active.hasPreVerifiedIntroShift) {
            return Integer.valueOf(-active.preVerifiedIntroShiftMs);
        }
        return null;
    }

    private LyricsService.Lyrics alignLyricsIfAudioReady(Session active, LyricsService.Lyrics raw) {
        if (raw == null || raw.instrumental || active == null) return raw;
        LyricAligner.VocalFeatures feat = ensureVocalFeatures(active);
        if (feat == null || feat.numFrames < 10) return raw;
        boolean fast = fastModeEnabled || active.fastMode || active.shortTrack;
        LyricsService.Lyrics aligned = fast
            ? LyricAligner.alignFast(raw, feat, computeShazamAudioHintMs(active))
            : LyricAligner.align(raw, feat, computeShazamAudioHintMs(active));
        return cleanModeEnabled ? LyricsService.censorLyrics(aligned) : aligned;
    }

    private void alignCurrentLyricsAsync(Session active, String expectedRequestKey) {
        if (active == null || expectedRequestKey == null || expectedRequestKey.isEmpty()) return;
        Thread t = new Thread(() -> {
            LyricAligner.VocalFeatures feat = ensureVocalFeatures(active);
            if (feat == null || feat.numFrames < 10) return;
            LyricsService.Lyrics raw = rawFetchedLyrics;
            if (raw == null || raw.instrumental || !expectedRequestKey.equals(lyricsRequestKey)) return;
            boolean fast = fastModeEnabled || active.fastMode || active.shortTrack;
            LyricsService.Lyrics rawAligned = fast
                ? LyricAligner.alignFast(raw, feat, computeShazamAudioHintMs(active))
                : LyricAligner.align(raw, feat, computeShazamAudioHintMs(active));
            LyricsService.Lyrics aligned = cleanModeEnabled ? LyricsService.censorLyrics(rawAligned) : rawAligned;
            if (aligned == null || !expectedRequestKey.equals(lyricsRequestKey) || rawFetchedLyrics != raw) return;
            LyricsService.Lyrics prevActive = activeLyrics;
            boolean switchedAlt = prevActive != null && (prevActive.synced.size() != aligned.synced.size()
                || (!aligned.synced.isEmpty() && !prevActive.synced.get(0).text.equals(aligned.synced.get(0).text)));
            ui.post(() -> {
                if (!expectedRequestKey.equals(lyricsRequestKey) || rawFetchedLyrics != raw) return;
                activeLyrics = aligned;
                if (switchedAlt) activeLyricsTranslation = null;
                displayedLyrics = null;
                displayedLyricIndex = Integer.MIN_VALUE;
                lastLoggedLyricEffPosMs = Integer.MIN_VALUE;
                lastLoggedLyricAtNs = 0L;
                lyricsAutoShiftMs = 0;
                lyricsAutoShiftSessionId = -1L;
                lyricsAutoShiftTarget = null;
                recordLyricsDiagEntry(session, pcmPlayer, aligned);
                renderLyricsNow();
            });
            if (switchedAlt && LyricsService.shouldOfferEnglishSubtitles(aligned)
                && expectedRequestKey.equals(lyricsRequestKey)) {
                try {
                    LyricsService.Translation translated = LyricsService.translateToEnglish(
                        aligned, () -> expectedRequestKey.equals(lyricsRequestKey)
                            && (activeLyrics == null || activeLyrics == aligned));
                    if (translated != null) {
                        ui.post(() -> {
                            if (!expectedRequestKey.equals(lyricsRequestKey) || activeLyrics != aligned) return;
                            activeLyricsTranslation = translated;
                            renderLyricsNow();
                        });
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }
        }, "song-sync lyric align");
        t.setDaemon(true);
        t.start();
    }

    private static Bitmap readCover(byte[] data) {
        if (data == null || data.length == 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (options.outWidth < 120 || options.outHeight < 120) return null;
        int longestSide = Math.max(options.outWidth, options.outHeight);
        options.inSampleSize = 1;
        while (longestSide / options.inSampleSize > 1024) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    private void renderLyricsNow() {
        if (!lyricsVisible) return;
        LyricsService.Lyrics lyrics = activeLyrics;
        LyricsService.Translation translation = activeLyricsTranslation;
        PcmPlayer activePlayer = pcmPlayer;
        Session active = session;
        int posMs = -1;
        int audioDurMs = 0;
        boolean liveSyncActive = false;
        boolean posIsAudioTimeline = started && activePlayer != null;
        if (posIsAudioTimeline) {
            posMs = activePlayer.lyricsPositionMs();
            audioDurMs = activePlayer.durationMs();
            liveSyncActive = active != null && active.matching && !active.uncertain && !active.sourcePaused;
        } else if (active != null && Double.isFinite(active.shazamOffsetSec)
            && active.shazamOffsetSec >= -15.0 && active.shazamClipStartNs > 0) {
            posMs = Math.max(0, (int) Math.round(
                active.shazamOffsetSec * 1000.0 + (System.nanoTime() - active.shazamClipStartNs) / 1_000_000.0));
            if (active == lyricClockSession && lastLyricPosition >= 0 && posMs < lastLyricPosition) {
                posMs = lastLyricPosition;
            }
        }

        if (active != null && active == lyricClockSession && (active.paused || active.sourcePaused)
            && lastLyricPosition >= 0) posMs = lastLyricPosition;
        lyricClockSession = active;
        lastLyricPosition = posMs;

        if (lyrics != null && lyrics.acousticallyAligned) {
            lyricsAutoShiftMs = 0;
        } else if (posIsAudioTimeline && active != null && active.matching
            && active.sync != null && lyrics != null && lyrics.hasSynced()
            && (active.sessionId != lyricsAutoShiftSessionId || lyrics != lyricsAutoShiftTarget)) {
            int computedShift = computeVerifiedIntroShiftMs(active, activePlayer, lyrics, audioDurMs);
            lyricsAutoShiftSessionId = active.sessionId;
            lyricsAutoShiftTarget = lyrics;
            lyricsAutoShiftMs = computedShift;
            if (computedShift != 0 && audioDurMs > 0 && foundTrack != null && !lyrics.instrumental) {
                int studioDurSec = Math.max(0, (int) Math.round((audioDurMs + computedShift) / 1000.0));
                String refetchToken = active.trackLabel + ":" + studioDurSec;
                if (studioDurSec > 0 && lyrics.durationSec > 0
                    && Math.abs(lyrics.durationSec - studioDurSec) > 4
                    && !refetchToken.equals(lyricsStudioRefetchKey)) {
                    lyricsStudioRefetchKey = refetchToken;
                    fetchLyricsAsync(
                        "track:" + foundTrack.key + ":" + foundTrack.title + ":studio" + studioDurSec,
                        foundTrack.title, foundTrack.artist, foundTrack.album, studioDurSec, foundTrack.fallbackLyrics);
                    return;
                }
            }
        }
        int appliedAutoShiftMs = (lyrics != null && lyrics.acousticallyAligned)
            ? 0 : (posIsAudioTimeline ? lyricsAutoShiftMs : 0);
        int effectivePosMs = posMs < 0 ? -1 : Math.max(0, posMs + appliedAutoShiftMs);
        int adjustedAudioDurMs = audioDurMs > 0
            ? Math.max(0, audioDurMs + (lyrics != null && lyrics.acousticallyAligned ? -lyrics.alignedShiftMs : appliedAutoShiftMs))
            : 0;

        updateLyricGuides(lyrics, translation);
        updateLyricsAltAndDiagVisibility(lyrics, active, activePlayer, posIsAudioTimeline, posMs,
            appliedAutoShiftMs, effectivePosMs, audioDurMs);

        if (lyrics == null || lyrics.instrumental || !lyrics.hasSynced() || effectivePosMs < 0 || "loading".equals(lyricsStatusText)) {
            clearLyricCue();
        }

        if ("loading".equals(lyricsStatusText)) {
            setTextIfChanged(lyricsHeader, "Lyrics · searching…");
            setLyricLines("", "Looking up synced lyrics…", null, "", "");
            lyricsPlainScroll.setVisibility(View.GONE);
            return;
        }
        if (lyrics == null) {
            boolean mismatch = "mismatch".equals(lyricsStatusText);
            setTextIfChanged(lyricsHeader, foundTrack == null && selected == null
                ? "Lyrics"
                : (mismatch ? "No lyrics matching this recording" : "No lyrics found"));
            setLyricLines(
                foundTrack == null && selected == null
                    ? "Choose or identify a song to load lyrics."
                    : (mismatch
                        ? "Available lyrics didn’t match this recording’s language or script."
                        : "Synced or plain lyrics weren’t found for this track."),
                "", null, "", "");
            lyricsPlainScroll.setVisibility(View.GONE);
            return;
        }
        setTextIfChanged(lyricsHeader, lyrics.statusLabel(adjustedAudioDurMs, liveSyncActive));
        if (lyrics.instrumental) {
            setLyricLines("", "Instrumental", null, "", "");
            lyricsPlainScroll.setVisibility(View.GONE);
            return;
        }
        if (lyrics.hasSynced()) {
            lyricsPlainScroll.setVisibility(View.GONE);
            List<LyricsService.Line> lines = lyrics.synced;
            if (effectivePosMs < 0) {
                setLyricLines("", "Waiting for sync…", null,
                    lines.size() > 0 ? formatSyncedLineWithSub(lines.get(0).text, 0, translation) : "",
                    lines.size() > 1 ? formatSyncedLineWithSub(lines.get(1).text, 1, translation) : "");
            } else {
                int idx = lyrics.activeIndexAt(effectivePosMs);
                boolean changed = displayedLyrics != lyrics || idx != displayedLyricIndex
                    || displayedTranslation != translation || displayedGuide != activeGuide;
                if (changed) {
                    boolean advance = displayedLyrics == lyrics && idx == displayedLyricIndex + 1;
                    int travel = lyricsNext1.getTop() - lyricsCurrent.getTop();
                    String cur = idx >= 0 ? lines.get(idx).text : "♪";
                    CharSequence prev = idx > 0 ? formatSyncedLineWithSub(lines.get(idx - 1).text, idx - 1, translation) : "";
                    CharSequence n1 = idx + 1 < lines.size() ? formatSyncedLineWithSub(lines.get(idx + 1).text, idx + 1, translation) : "";
                    CharSequence n2 = idx + 2 < lines.size() ? formatSyncedLineWithSub(lines.get(idx + 2).text, idx + 2, translation) : "";
                    setLyricLines(prev, cur, readingAndTranslation(cur, idx, translation), n1, n2);
                    displayedLyrics = lyrics;
                    displayedTranslation = translation;
                    displayedLyricIndex = idx;
                    displayedGuide = activeGuide;
                    lyricRows.animate().cancel();
                    lyricRows.setTranslationY(0f);
                    if (advance && mobile.motionEnabled() && travel > 0 && mobile.currentTab() == Tab.PLAYER) {
                        lyricRows.setTranslationY(Math.min(travel, mobile.dp(48)));
                        lyricRows.animate().translationY(0f).setDuration(260)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                    }
                }
                boolean playing = active == null || (!active.paused && !active.sourcePaused);
                float rate = playing ? (started && activePlayer != null ? activePlayer.currentSpeed : 1f) : 0f;
                LyricCue cue = idx < 0 || "♪".equals(lines.get(idx).text) ? null : lyrics.cueAt(idx);
                if (cue != null && !cue.wordTimed) cue = null;
                lyricsCurrent.follow(cue, effectivePosMs, rate);
                logLyricsSyncSample(active, activePlayer, lyrics, posMs, effectivePosMs, audioDurMs, idx);
            }
            return;
        }
        setLyricLines("", "", null, "", "");
        if (plainLyrics != lyrics || plainTranslation != translation || plainGuide != activeGuide) {
            lyricsPlain.setText(buildInterleavedPlainLyrics(lyrics, translation));
            lyricsPlainScroll.scrollTo(0, 0);
            plainLyrics = lyrics;
            plainTranslation = translation;
            plainGuide = activeGuide;
        }
        lyricsPlainScroll.setVisibility(View.VISIBLE);
    }

    private static int computeVerifiedIntroShiftMs(
        Session active, PcmPlayer activePlayer, LyricsService.Lyrics lyrics, int audioDurMs
    ) {
        if (active == null || active.sync == null || lyrics == null
            || !Double.isFinite(active.shazamOffsetSec) || active.shazamOffsetSec < -15.0
            || active.shazamClipStartNs <= 0L) {
            return 0;
        }
        long nowNs = System.nanoTime();
        double elapsedMs = (nowNs - active.shazamClipStartNs) / 1_000_000.0;
        double shazamNowMs = Math.max(0.0, active.shazamOffsetSec * 1000.0 + elapsedMs);
        double audioNowMs = active.sync.millisecondsAt(nowNs);
        return LyricsService.computeIntroShiftMs(
            shazamNowMs, audioNowMs, audioDurMs, lyrics.durationSec,
            elapsedMs, active.hasPreVerifiedIntroShift, active.preVerifiedIntroShiftMs);
    }

    private CharSequence formatSyncedLineWithSub(
        String orig, int lineIdx, LyricsService.Translation tr
    ) {
        String sub = readingAndTranslation(orig, lineIdx, tr);
        if (sub.isEmpty()) return orig;
        SpannableStringBuilder ssb = new SpannableStringBuilder(orig);
        int subStart = ssb.length() + 1;
        ssb.append('\n').append(sub);
        ssb.setSpan(new RelativeSizeSpan(0.76f), subStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ssb.setSpan(new ForegroundColorSpan(0x99ffffff), subStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return ssb;
    }

    private String readingAndTranslation(String text, int index, LyricsService.Translation tr) {
        if (activeGuide == PRONUNCIATION) return readings.of(text);
        if (activeGuide != TRANSLATION || tr == null || index < 0 || index >= tr.syncedLines.size()) return "";
        String line = tr.syncedLines.get(index).trim();
        return line.equalsIgnoreCase(text) ? "" : line;
    }

    private void clearLyricCue() {
        if (displayedLyrics != null) {
            displayedLyrics = null;
            lyricsCurrent.follow(null, 0, 0);
            lyricRows.animate().cancel();
            lyricRows.setTranslationY(0f);
        }
    }

    private CharSequence buildInterleavedPlainLyrics(
        LyricsService.Lyrics lyrics, LyricsService.Translation translation
    ) {
        if (activeGuide == ORIGINAL) return lyrics.plain;
        List<String> trLines = Collections.emptyList();
        if (activeGuide == TRANSLATION && translation != null) {
            trLines = translation.plainTranslatedLines;
            if (trLines.isEmpty()) trLines = Arrays.asList(translation.plainText.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1));
        }
        String[] origLines = lyrics.plain.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        SpannableStringBuilder out = new SpannableStringBuilder();
        for (int i = 0; i < origLines.length; i++) {
            String orig = origLines[i].trim();
            if (orig.isEmpty()) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                out.append('\n');
                continue;
            }
            if (out.length() > 0) out.append('\n');
            out.append(orig);
            String tr = activeGuide == PRONUNCIATION ? readings.of(orig) : i < trLines.size() ? trLines.get(i).trim() : "";
            if (!tr.isEmpty() && !tr.equalsIgnoreCase(orig)) {
                int subStart = out.length() + 1;
                out.append('\n').append(tr);
                out.setSpan(new RelativeSizeSpan(0.84f), subStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(0xffd6ced7), subStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return out;
    }

    private void setLyricLines(
        CharSequence prev, CharSequence current, String subtitle, CharSequence next1, CharSequence next2
    ) {
        setLineView(lyricsPrev, prev);
        setLineView(lyricsCurrent, current);
        setLineView(lyricsSubtitle, subtitle);
        setLineView(lyricsNext1, next1);
        setLineView(lyricsNext2, next2);
    }

    private void logLyricsLoaded(
        String requestKey, String queryTitle, String queryArtist, int queryDurationSec, LyricsService.Lyrics fetched
    ) {
        Session active = session;
        PcmPlayer player = pcmPlayer;
        AudioInput.Decoded decoded = active == null ? null : active.decoded;
        int audioDurMs = (started && player != null)
            ? player.durationMs()
            : (decoded != null ? decoded.durationMs() : selectedDurationMs);
        JSONObject evt = new JSONObject();
        try {
            evt.put("event", "lyrics_loaded");
            evt.put("at_unix_ms", System.currentTimeMillis());
            if (active != null) evt.put("session_id", active.sessionId);
            evt.put("request_key", requestKey == null ? "" : requestKey);
            evt.put("query_title", queryTitle == null ? "" : queryTitle);
            evt.put("query_artist", queryArtist == null ? "" : queryArtist);
            evt.put("query_duration_sec", queryDurationSec);
            evt.put("audio_duration_ms", audioDurMs);
            evt.put("found", fetched != null);
            if (fetched != null) {
                evt.put("source", fetched.source);
                evt.put("lrc_title", fetched.title);
                evt.put("lrc_artist", fetched.artist);
                evt.put("lrc_duration_sec", fetched.durationSec);
                if (audioDurMs > 0 && fetched.durationSec > 0) {
                    evt.put("duration_diff_ms", audioDurMs - fetched.durationSec * 1000L);
                }
                evt.put("instrumental", fetched.instrumental);
                evt.put("has_synced", fetched.hasSynced());
                evt.put("synced_count", fetched.synced.size());
                evt.put("has_word_timings", fetched.hasWordTimings());
                evt.put("acoustically_aligned", fetched.acousticallyAligned);
                if (fetched.acousticallyAligned) {
                    evt.put("aligned_shift_ms", fetched.alignedShiftMs);
                    evt.put("aligned_tempo_scale", Math.round(fetched.alignedTempoScale * 10000.0) / 10000.0);
                    evt.put("aligned_confidence", Math.round(fetched.alignedConfidence * 1000.0) / 1000.0);
                }
                evt.put("alt_count", fetched.alternates.size());
                evt.put("alt_index", activeLyricsAltIndex);
                evt.put("lyrics_auto_shift_ms", lyricsAutoShiftMs);
                if (active != null && active.hasPreVerifiedIntroShift) {
                    evt.put("pre_verified_intro_shift_ms", active.preVerifiedIntroShiftMs);
                }
                if (!fetched.synced.isEmpty()) {
                    LyricsService.Line first = fetched.synced.get(0);
                    LyricsService.Line last = fetched.synced.get(fetched.synced.size() - 1);
                    evt.put("first_line_ms", first.timeMs);
                    evt.put("first_line_text", first.text);
                    evt.put("last_line_ms", last.timeMs);
                }
            }
            Log.i("SongSyncLyrics", evt.toString());
            runOnLogWriter(() -> {
                try {
                    syncLog.mark(evt);
                } catch (IOException ignored) {
                }
            });
            recordLyricsDiagEntry(active, player, fetched);
        } catch (JSONException ignored) {
        }
    }

    private void toggleLyricsDiag() {
        if (!devMode) {
            lyricsDiagOpen = false;
            return;
        }
        lyricsDiagOpen = !lyricsDiagOpen;
        renderLyricsNow();
    }

    private void updateLyricsAltAndDiagVisibility(
        LyricsService.Lyrics lyrics,
        Session active,
        PcmPlayer activePlayer,
        boolean posIsAudioTimeline,
        int posMs,
        int appliedAutoShiftMs,
        int effectivePosMs,
        int audioDurMs
    ) {
        boolean showDiag = devMode && lyricsDiagOpen;
        if (lyricsDiagToggle != null) {
            lyricsDiagToggle.setVisibility(devMode ? View.VISIBLE : View.GONE);
            setTextIfChanged(lyricsDiagToggle, showDiag ? "Diag ▾" : "Diag");
        }
        if (lyricsDiagView == null || lyricsDiagScroll == null) return;
        if (!showDiag) {
            lyricsDiagScroll.setVisibility(View.GONE);
            return;
        }
        lyricsDiagScroll.setVisibility(View.VISIBLE);
        String src = posIsAudioTimeline ? "player" : "shazam_est";
        String st = active != null ? active.syncTracker.state.name() : "IDLE";
        float spd = activePlayer != null ? activePlayer.currentSpeed : 1f;
        double hqOff = activePlayer != null ? activePlayer.hqOffsetMs : 0.0;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
            "src=%s state=%s spd=%.3fx | pos=%s auto=%+dms eff=%s\n",
            src, st, spd, formatMsClock(posMs), appliedAutoShiftMs, formatMsClock(effectivePosMs)));
        if (lyrics != null) {
            int lrcMs = lyrics.durationSec * 1000;
            int diffMs = (audioDurMs > 0 && lrcMs > 0) ? (audioDurMs - lrcMs) : 0;
            sb.append(String.format(Locale.ROOT,
                "dur audio=%s lrc=%s diff=%+ds | ver=%d/%d (%s)\n",
                formatSecOrDash(audioDurMs), formatSecOrDash(lrcMs),
                Math.round(diffMs / 1000.0),
                activeLyricsAltIndex + 1, Math.max(1, lyrics.alternates.size()), lyrics.source));
            if (lyrics.hasSynced() && effectivePosMs >= 0) {
                int idx = lyrics.activeIndexAt(effectivePosMs);
                int curT = idx >= 0 ? lyrics.synced.get(idx).timeMs : 0;
                int nextT = (idx + 1 < lyrics.synced.size()) ? lyrics.synced.get(idx + 1).timeMs : -1;
                int delta = idx >= 0 ? (effectivePosMs - curT) : 0;
                sb.append(String.format(Locale.ROOT,
                    "line %d/%d [%s..%s] elapsed=%+dms\n",
                    idx + 1, lyrics.synced.size(),
                    formatMsClock(curT), formatMsClock(nextT), delta));
            }
        } else {
            sb.append("lrc=none (").append(lyricsStatusText).append(")\n");
        }
        String shz = (active != null && Double.isFinite(active.shazamOffsetSec))
            ? String.format(Locale.ROOT, "%.2fs", active.shazamOffsetSec) : "-";
        int preShift = active != null && active.hasPreVerifiedIntroShift ? active.preVerifiedIntroShiftMs : 0;
        String alignStr = (lyrics != null && lyrics.acousticallyAligned)
            ? String.format(Locale.ROOT, "%+dms@%.3fx(c=%.2f)",
                lyrics.alignedShiftMs, lyrics.alignedTempoScale, lyrics.alignedConfidence)
            : "pending";
        sb.append(String.format(Locale.ROOT,
            "align=%s | shz=%s pre=%+dms hq=%+.1fms | bwd=%d%s",
            alignStr, shz, preShift, hqOff, lyricBackwardJumps,
            lastLyricBackwardDesc.isEmpty() ? "" : (" [" + lastLyricBackwardDesc + "]")));
        List<LyricsDiagStore.Entry> prevEntries = new ArrayList<>();
        long activeSid = active != null ? active.sessionId : -1L;
        for (LyricsDiagStore.Entry e : lyricsDiagEntries) {
            if (activeSid > 0L && e.sessionId == activeSid) continue;
            prevEntries.add(e);
        }
        if (!prevEntries.isEmpty()) {
            sb.append("\n\nPrevious songs (").append(prevEntries.size()).append("):");
            for (LyricsDiagStore.Entry e : prevEntries) {
                sb.append('\n').append(e.formatSummary());
            }
        }
        setTextIfChanged(lyricsDiagView, sb.toString());
    }

    private boolean hasExportableLogs() {
        return (syncLog != null && syncLog.hasMarks()) || !lyricsDiagEntries.isEmpty();
    }

    private void recordLyricsDiagEntry(Session active, PcmPlayer player, LyricsService.Lyrics lyrics) {
        if (lyricsDiagStore == null || active == null || active.sessionId <= 0L) return;
        String fallbackLabel = trackLabel != null ? trackLabel : "";
        if (NO_RECORDING.equals(fallbackLabel) || "Waiting for next song…".equals(fallbackLabel)) {
            fallbackLabel = "";
        }
        String track = !active.trackLabel.isEmpty() ? active.trackLabel : fallbackLabel;
        if (track.isEmpty() && lyrics != null && !lyrics.title.isEmpty()) {
            track = lyrics.artist.isEmpty() ? lyrics.title : (lyrics.artist + " - " + lyrics.title);
        }
        if ((track.isEmpty() || NO_RECORDING.equals(track) || "Waiting for next song…".equals(track))
            && lyrics == null) {
            return;
        }
        int audioDurMs = (started && player != null)
            ? player.durationMs()
            : (active.decoded != null ? active.decoded.durationMs()
                : (player != null ? player.durationMs() : selectedDurationMs));
        LyricsDiagStore.Entry entry = new LyricsDiagStore.Entry(
            active.sessionId,
            System.currentTimeMillis(),
            track,
            lyrics != null ? lyrics.source : "",
            audioDurMs,
            lyrics != null ? lyrics.durationSec : 0,
            lyrics != null ? lyrics.synced.size() : 0,
            lyrics != null && lyrics.acousticallyAligned,
            lyrics != null ? lyrics.alignedShiftMs : 0,
            lyrics != null ? lyrics.alignedTempoScale : 1.0,
            lyrics != null ? lyrics.alignedConfidence : 0.0,
            active.shazamOffsetSec,
            active.hasPreVerifiedIntroShift ? active.preVerifiedIntroShiftMs : 0,
            activeLyricsAltIndex,
            lyrics != null ? lyrics.alternates.size() : 0,
            lyricBackwardJumps,
            lastLyricBackwardDesc,
            active.syncTracker != null ? active.syncTracker.state.name() : ""
        );
        runOnLogWriter(() -> {
            List<LyricsDiagStore.Entry> updated = lyricsDiagStore.upsert(entry);
            ui.post(() -> {
                lyricsDiagEntries = updated;
                if (!isDestroyed()) {
                    if (session == null && exportLog != null) exportLog.setEnabled(hasExportableLogs());
                    if (lyricsDiagOpen || devMode) renderLyricsNow();
                }
            });
        });
    }

    private static String formatMsClock(int ms) {
        if (ms < 0) return "--";
        int totalSec = ms / 1000;
        int remMs = ms % 1000;
        return String.format(Locale.ROOT, "%d:%02d.%03d", totalSec / 60, totalSec % 60, remMs);
    }

    private static String formatSecOrDash(int ms) {
        if (ms <= 0) return "--";
        int s = Math.round(ms / 1000.0f);
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private void logLyricsSyncSample(
        Session active, PcmPlayer activePlayer, LyricsService.Lyrics lyrics,
        int posMs, int effectivePosMs, int audioDurMs, int idx
    ) {
        long now = System.nanoTime();
        String reqKey = lyricsRequestKey + ":" + lyricsAutoShiftMs + ":" + activeLyricsAltIndex;
        boolean reqChanged = !reqKey.equals(lastLoggedLyricReqKey);
        boolean backwardIdx = !reqChanged && lastLoggedLyricIdx != Integer.MIN_VALUE && idx < lastLoggedLyricIdx;
        boolean backwardEff = !reqChanged && lastLoggedLyricEffPosMs != Integer.MIN_VALUE
            && (effectivePosMs + 300 < lastLoggedLyricEffPosMs);
        boolean isBackward = backwardIdx || backwardEff;
        if (isBackward) {
            lyricBackwardJumps++;
            lastLyricBackwardDesc = lastLoggedLyricIdx + "->" + idx
                + (lastLoggedLyricEffPosMs != Integer.MIN_VALUE
                    ? " (" + (effectivePosMs - lastLoggedLyricEffPosMs) + "ms)"
                    : "");
            recordLyricsDiagEntry(active, activePlayer, lyrics);
        }
        if (!reqChanged && !isBackward
            && idx == lastLoggedLyricIdx
            && (now - lastLoggedLyricAtNs) < 3_500_000_000L) {
            return;
        }
        int prevIdx = lastLoggedLyricIdx;
        int prevEff = lastLoggedLyricEffPosMs;
        lastLoggedLyricReqKey = reqKey;
        lastLoggedLyricIdx = idx;
        lastLoggedLyricEffPosMs = effectivePosMs;
        lastLoggedLyricAtNs = now;
        JSONObject evt = new JSONObject();
        try {
            evt.put("event", "lyrics_sync");
            evt.put("at_unix_ms", System.currentTimeMillis());
            evt.put("pos_source", (started && activePlayer != null) ? "player" : "shazam_est");
            evt.put("alt_index", activeLyricsAltIndex);
            evt.put("alt_count", lyrics.alternates.size());
            if (isBackward) {
                evt.put("backward", true);
                evt.put("prev_line_idx", prevIdx);
                evt.put("prev_effective_pos_ms", prevEff);
                evt.put("jump_delta_ms", effectivePosMs - prevEff);
            }
            if (active != null) {
                evt.put("session_id", active.sessionId);
                evt.put("track", active.trackLabel.isEmpty() ? trackLabel : active.trackLabel);
                evt.put("matching", active.matching);
                evt.put("uncertain", active.uncertain);
                evt.put("source_paused", active.sourcePaused);
                evt.put("sync_state", active.syncTracker.state.name());
                evt.put("hq_upgraded", active.hqUpgraded);
                if (Double.isFinite(active.shazamOffsetSec)) {
                    evt.put("shazam_offset_sec", Math.round(active.shazamOffsetSec * 1000.0) / 1000.0);
                    if (active.shazamClipStartNs > 0L) {
                        evt.put("shazam_elapsed_ms", Math.round((now - active.shazamClipStartNs) / 1_000_000.0));
                    }
                }
                if (active.hasPreVerifiedIntroShift) {
                    evt.put("pre_verified_intro_shift_ms", active.preVerifiedIntroShiftMs);
                }
            }
            evt.put("started", started);
            evt.put("pos_ms", posMs);
            evt.put("effective_pos_ms", effectivePosMs);
            evt.put("lyrics_auto_shift_ms", lyricsAutoShiftMs);
            evt.put("acoustically_aligned", lyrics.acousticallyAligned);
            if (lyrics.acousticallyAligned) {
                evt.put("aligned_shift_ms", lyrics.alignedShiftMs);
                evt.put("aligned_tempo_scale", Math.round(lyrics.alignedTempoScale * 10000.0) / 10000.0);
                evt.put("aligned_confidence", Math.round(lyrics.alignedConfidence * 1000.0) / 1000.0);
            }
            evt.put("audio_duration_ms", audioDurMs);
            evt.put("lrc_duration_sec", lyrics.durationSec);
            if (audioDurMs > 0 && lyrics.durationSec > 0) {
                evt.put("duration_diff_ms", audioDurMs - lyrics.durationSec * 1000L);
            }
            evt.put("advance_ms", advanceMs);
            if (activePlayer != null) {
                evt.put("hq_offset_ms", Math.round(activePlayer.hqOffsetMs * 10.0) / 10.0);
                evt.put("player_speed", Math.round(activePlayer.currentSpeed * 10000.0) / 10000.0);
            }
            evt.put("line_idx", idx);
            if (idx >= 0 && idx < lyrics.synced.size()) {
                LyricsService.Line line = lyrics.synced.get(idx);
                evt.put("line_time_ms", line.timeMs);
                evt.put("line_elapsed_ms", effectivePosMs - line.timeMs);
                evt.put("line_text", line.text);
                if (idx + 1 < lyrics.synced.size()) {
                    evt.put("next_line_time_ms", lyrics.synced.get(idx + 1).timeMs);
                }
                LyricsService.WordSpan span = lyrics.wordHighlightAt(idx, effectivePosMs);
                evt.put("word_active_start", span.activeStart);
                evt.put("word_active_end", span.activeEnd);
            }
            Log.i("SongSyncLyrics", evt.toString());
            runOnLogWriter(() -> {
                try {
                    syncLog.mark(evt);
                } catch (IOException ignored) {
                }
            });
        } catch (JSONException ignored) {
        }
    }

    private static boolean setLineView(TextView view, CharSequence text) {
        if (text == null || text.length() == 0) {
            view.setVisibility(View.GONE);
            return false;
        }
        boolean changed = view.getVisibility() != View.VISIBLE || !TextUtils.equals(view.getText(), text);
        setTextIfChanged(view, text);
        view.setVisibility(View.VISIBLE);
        return changed;
    }

    static String clock(int milliseconds) {
        int seconds = Math.max(0, milliseconds / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void pickAudio() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("audio/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(intent, AUDIO_PICKER);
        } catch (ActivityNotFoundException error) {
            status.setText("No file picker is available on this device.");
        }
    }

    private void markSyncIssue() {
        Session active = session;
        PcmPlayer activePlayer = pcmPlayer;
        if (active == null || !started || activePlayer == null) return;
        try {
            PlaybackPosition current = readPlaybackPosition(activePlayer);
            int markIndex = ++active.markCount;
            JSONObject event = new JSONObject();
            event.put("event", "mark");
            event.put("session_id", active.sessionId);
            event.put("marked_at_unix_ms", System.currentTimeMillis());
            event.put("mark_index", markIndex);
            event.put("session_age_ms", Math.max(0L, (current.atNs - active.startedAtNs) / 1_000_000L));
            event.put("preview", versionName);
            event.put("sync_state", active.syncTracker.state.name());
            event.put("verification_status", active.syncTracker.verification.name());
            event.put("track", trackLabel);
            event.put("player_position_ms", Math.round(current.milliseconds));
            event.put("player_timestamp_available", current.timestamped);
            event.put("player_speed", activePlayer.currentSpeed);
            event.put("cursor_remaining_ms", Math.round(activePlayer.cursorRemainingMs * 10.0) / 10.0);
            event.put("output_latency_ms", activePlayer.outputLatencyMs);
            event.put("output_sample_rate", activePlayer.outputSampleRate);
            event.put("output_low_latency", activePlayer.lowLatency);
            if (activePlayer.hasCalibratedOffset) {
                event.put("speaker_calibration_ms", activePlayer.calibratedSpeakerOffsetMs);
            }
            event.put("speaker_auto_offset_ms", active.autoSpeakerOffsetMs);
            event.put("speaker_active_offset_ms", activePlayer.activeSpeakerOffsetMs);
            event.put("speaker_probe_state", active.speakerProbeState);
            if (activePlayer.outputTimestampRawOffsetMs != Long.MIN_VALUE) {
                event.put("output_timestamp_raw_offset_ms", activePlayer.outputTimestampRawOffsetMs);
            }
            if (!activePlayer.routedOutputDevice.isEmpty()) {
                event.put("routed_output_device", activePlayer.routedOutputDevice);
            }
            event.put("jump_count", activePlayer.jumpCount);
            if (activePlayer.lastJumpAtNs > 0) {
                event.put("last_jump_age_ms", Math.max(0, (current.atNs - activePlayer.lastJumpAtNs) / 1_000_000L));
            }
            event.put("track_underruns", activePlayer.underrunCount);
            AudioInput.Decoded decoded = active.decoded;
            if (decoded != null) {
                event.put("audio_sample_rate", decoded.sampleRate);
                event.put("audio_channels", decoded.channels);
            }
            event.put("manual_advance_ms", advanceMs);
            event.put("sync_paused", active.paused);
            event.put("awaiting_resync", active.awaitingResync);
            event.put("seeking", false);
            event.put("status", status.getText().toString());
            event.put("device", Build.MODEL);
            event.put("last_check_outcome", active.lastCheckOutcome);
            if (active.lastCheckAtNs > 0) {
                event.put("last_check_age_ms", Math.max(0, (current.atNs - active.lastCheckAtNs) / 1_000_000L));
            }
            if (active.lastCaptureAgeMs >= 0) {
                event.put("last_capture_age_ms", active.lastCaptureAgeMs);
            }
            if (Double.isFinite(active.lastMicDbfs)) {
                event.put("mic_dbfs", Math.round(active.lastMicDbfs * 10.0) / 10.0);
            }
            if (active.micSampleRate > 0) {
                event.put("mic_sample_rate", active.micSampleRate);
                event.put("mic_audio_source", active.micAudioSource);
            }
            if (active.micTimestampDelayMs >= 0) {
                event.put("mic_timestamp_delay_ms", active.micTimestampDelayMs);
            }
            if (active.micTimestampRawOffsetMs != Long.MIN_VALUE) {
                event.put("mic_timestamp_raw_offset_ms", active.micTimestampRawOffsetMs);
            }
            event.put("consecutive_misses", active.consecutiveMisses);
            Observation match = active.sync;
            Observation pending = active.pending;
            String summary = "uncertain";
            if (match != null) {
                boolean currentMatch = hasCurrentMatch(active, match, current.atNs);
                event.put("last_match_age_ms", Math.max(0, (current.atNs - match.capturedAtNs) / 1_000_000L));
                event.put("match_score", match.score);
                event.put("match_method", match.method);
                event.put("mic_timestamp_available", match.timestamped);
                event.put("match_current", currentMatch);
                double source = match.millisecondsAt(current.atNs);
                double clockError = source - current.milliseconds;
                long playbackError = Math.round(clockError + advanceMs);
                event.put("estimated_source_position_ms", Math.round(source));
                event.put("clock_error_ms", Math.round(clockError));
                event.put("estimated_playback_error_ms", playbackError);
                if (currentMatch) {
                    summary = String.format(Locale.ROOT, "%+d ms", playbackError);
                }
                if (pending != null && current.atNs - pending.capturedAtNs <= 6_000_000_000L) {
                    event.put("pending_shift_ms", Math.round(pending.shiftFrom(match)));
                    event.put("pending_match_score", pending.score);
                    event.put("pending_match_method", pending.method);
                }
            }
            JSONObject soFar = new JSONObject();
            active.putSummaryFields(soFar);
            event.put("song_summary_so_far", soFar);
            event.put("recent_timeline", active.snapshotTimeline(current.atNs));
            writeSyncEvent(event);
            showLogStatus("Marked #" + markIndex + " at " + clock((int) Math.round(current.milliseconds))
                + " (" + summary + ").");
        } catch (JSONException | RuntimeException error) {
            showLogStatus("Couldn’t save this sync marker.");
        }
    }

    private void runOnLogWriter(Runnable task) {
        if (logWriter.isShutdown()) return;
        try {
            logWriter.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void writeSyncEvent(JSONObject event) {
        runOnLogWriter(() -> {
            try {
                syncLog.mark(event);
            } catch (IOException ignored) {
            }
        });
    }

    private String buildLogExportFilename() {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        String raw = "";
        if (foundTrack != null && foundTrack.title != null && !foundTrack.title.trim().isEmpty()) {
            raw = foundTrack.title.trim();
        } else if (!trackLabel.isEmpty() && !NO_RECORDING.equals(trackLabel)
            && !"Waiting for next song…".equals(trackLabel)) {
            raw = trackLabel;
        }
        String slug = raw.toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9]+", "-")
            .replaceAll("^-+|-+$", "");
        if (slug.length() > 28) {
            slug = slug.substring(0, 28).replaceAll("-+$", "");
        }
        return slug.isEmpty()
            ? "song-sync-" + stamp + ".jsonl"
            : "song-sync-" + slug + "-" + stamp + ".jsonl";
    }

    private void pickLogDestination() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, buildLogExportFilename());
        try {
            startActivityForResult(intent, EXPORT_LOG);
        } catch (ActivityNotFoundException error) {
            showLogStatus("No file picker is available on this device.");
        }
    }

    private void exportSyncLog(Uri destination) {
        runOnLogWriter(() -> {
            try (OutputStream output = getContentResolver().openOutputStream(destination)) {
                if (output == null) throw new IOException("No output stream");
                syncLog.export(output);
                lyricsDiagStore.export(output);
            } catch (IOException | RuntimeException error) {
                ui.post(() -> showLogStatus("Couldn’t export the sync log."));
                return;
            }
            ui.post(() -> showLogStatus("Sync log saved."));
        });
    }

    private void showLogStatus(String message) {
        logStatus.setText(message);
        logStatus.setVisibility(View.VISIBLE);
        settingsLogStatus.setText(message);
        settingsLogStatus.setVisibility(View.VISIBLE);
    }

    private void setDevMode(boolean enabled) {
        if (devMode == enabled) return;
        devMode = enabled;
        prefs().edit().putBoolean("dev_mode_logs", devMode).apply();
        refreshDevUi();
        refreshOutputDeviceStatus();
        if (devMode) {
            devLog("dev_enabled", "Developer sync/unsync logging enabled.", session, System.nanoTime(), null, null, 0L);
        }
    }

    private void clearDevLogs() {
        new AlertDialog.Builder(this)
            .setTitle("Clear sync logs?")
            .setMessage("This deletes all saved sync markers and developer logs on this device.")
            .setPositiveButton("Clear", (dialog, which) -> {
                synchronized (devLines) {
                    devLines.clear();
                }
                runOnLogWriter(() -> {
                    syncLog.clear();
                    lyricsDiagStore.clear();
                    ui.post(() -> {
                        lyricsDiagEntries = Collections.emptyList();
                        if (session == null) exportLog.setEnabled(hasExportableLogs());
                        refreshDevUi();
                        renderLyricsNow();
                        showLogStatus("Logs cleared.");
                    });
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void refreshDevUi() {
        if (devToggle == null || devClear == null || devPanel == null) return;
        if (devToggle.isChecked() != devMode) devToggle.setChecked(devMode);
        int vis = devMode ? View.VISIBLE : View.GONE;
        devClear.setVisibility(vis);
        devPanel.setVisibility(vis);
        if (lyricsDiagToggle != null) lyricsDiagToggle.setVisibility(vis);
        if (devMode) {
            Session active = session;
            StringBuilder header = new StringBuilder();
            if (active != null) {
                PlaybackTiming.SyncTracker st = active.syncTracker;
                long ageVerifiedMs = st.lastVerifiedAtNs > 0L
                    ? Math.max(0L, (System.nanoTime() - st.lastVerifiedAtNs) / 1_000_000L) : -1L;
                header.append(String.format(Locale.ROOT,
                    "State: %s (%s)\nCandidate: %s\nOffset: %+.0f ms | Verified: %s\nConf id=%.2f align=%.2f snr=%.2f stable=%d",
                    st.state.name(), st.verification.name(),
                    active.trackLabel.isEmpty() ? trackLabel : active.trackLabel,
                    st.lastAlignmentErrorMs,
                    ageVerifiedMs >= 0L ? String.format(Locale.ROOT, "%.1fs ago", ageVerifiedMs / 1000.0) : "never",
                    st.lastIdConfidence, st.lastAlignmentConfidence, st.lastSignalQuality, st.stabilityCount));
            } else {
                header.append("State: IDLE | No active session");
            }
            synchronized (devLines) {
                if (devLines.isEmpty()) {
                    header.append("\nWaiting for sync/unsync events…");
                } else {
                    for (String line : devLines) {
                        header.append('\n').append(line);
                    }
                }
            }
            devPanel.setText(header.toString());
        }
    }

    private void devLog(
        String transition,
        String details,
        Session active,
        long atNs,
        Double errorMs,
        Double score,
        long unsyncDurationMs
    ) {
        String severity = (transition.contains("error") || transition.contains("fail"))
            ? "ERROR"
            : (transition.contains("unsync") || transition.contains("lost") || transition.contains("pause"))
                ? "WARNING"
                : "INFO";
        devLogStructured(transition, severity, details, active, atNs, errorMs, score, unsyncDurationMs, null);
    }

    private void devLogStructured(
        String eventType,
        String severity,
        String reason,
        Session active,
        long atNs,
        Double errorMs,
        Double score,
        long durationMs,
        PlaybackTiming.SyncState prevState
    ) {
        if (!devMode) return;
        long ageMs = active != null && atNs > 0 ? Math.max(0L, (atNs - active.startedAtNs) / 1_000_000L) : 0L;
        PcmPlayer player = pcmPlayer;
        int posMs = started && player != null ? player.positionMs() : -1;
        PlaybackTiming.SyncTracker st = active != null ? active.syncTracker : null;
        String curState = st != null ? st.state.name() : "IDLE";
        String prevName = prevState != null ? prevState.name() : curState;
        if ("INFO".equals(severity) && active != null) {
            String key = eventType + "|" + curState + "|" + reason;
            if (key.equals(active.lastLoggedDevKey) && errorMs == null) return;
            active.lastLoggedDevKey = key;
        }
        StringBuilder line = new StringBuilder();
        line.append(String.format(Locale.ROOT, "[%.1fs] [%s] %s", ageMs / 1000.0, severity, eventType.toUpperCase(Locale.ROOT)));
        if (posMs >= 0) line.append(" pos=").append(clock(posMs));
        if (errorMs != null && Double.isFinite(errorMs)) {
            line.append(String.format(Locale.ROOT, " offset=%+.0fms", errorMs));
        }
        if (score != null && Double.isFinite(score)) {
            line.append(String.format(Locale.ROOT, " conf=%.2f", score));
        }
        if (durationMs > 0) {
            line.append(" dur=").append(durationMs).append("ms");
        }
        if (reason != null && !reason.isEmpty()) {
            line.append(" · ").append(reason);
        }
        final String formatted = line.toString();
        synchronized (devLines) {
            while (devLines.size() >= 10) devLines.removeFirst();
            devLines.addLast(formatted);
        }
        ui.post(this::refreshDevUi);
        JSONObject ev = new JSONObject();
        try {
            ev.put("event", "dev_sync");
            ev.put("event_type", eventType.toUpperCase(Locale.ROOT));
            ev.put("severity", severity);
            ev.put("preview", versionName);
            ev.put("timestamp_ms", System.currentTimeMillis());
            ev.put("transition", eventType);
            if (active != null) {
                ev.put("session_id", active.sessionId);
                ev.put("attempt_id", st.attemptId);
                ev.put("session_age_ms", ageMs);
                ev.put("current_state", curState);
                ev.put("previous_state", prevName);
                ev.put("track_id", active.trackLabel.isEmpty() ? trackLabel : active.trackLabel);
                ev.put("id_confidence", Math.round(st.lastIdConfidence * 1000.0) / 1000.0);
                ev.put("alignment_confidence", Math.round(st.lastAlignmentConfidence * 1000.0) / 1000.0);
                ev.put("signal_quality", Math.round(st.lastSignalQuality * 1000.0) / 1000.0);
                ev.put("stability_count", st.stabilityCount);
            }
            if (posMs >= 0) ev.put("player_position_ms", posMs);
            if (errorMs != null && Double.isFinite(errorMs)) ev.put("measured_offset_ms", Math.round(errorMs));
            if (score != null && Double.isFinite(score)) ev.put("confidence", Math.round(score * 1000.0) / 1000.0);
            if (durationMs > 0) ev.put("duration_ms", durationMs);
            if (reason != null && !reason.isEmpty()) ev.put("reason", reason);
            writeSyncEvent(ev);
        } catch (JSONException ignored) {
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        Uri file = data.getData();
        if (file == null) return;
        if (request == EXPORT_LOG) {
            exportSyncLog(file);
            return;
        }
        if (request != AUDIO_PICKER) return;
        final int generation = ++audioImportGeneration;
        String pickedName = "Selected recording";
        try (Cursor cursor = getContentResolver().query(
            file, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                pickedName = cursor.getString(0);
            }
        } catch (RuntimeException ignored) {
            // The display name is optional for providers that can still stream audio.
        }
        final String displayName = pickedName;
        status.setText("Saving uploaded song…");
        runOnLogWriter(() -> {
            File staged = null;
            UploadLibrary.UploadedSong savedSong = null;
            try {
                staged = File.createTempFile("upload-stage-", ".tmp", getCacheDir());
                try (java.io.InputStream in = getContentResolver().openInputStream(file);
                     OutputStream out = new java.io.FileOutputStream(staged)) {
                    if (in == null) throw new IOException("Unable to open picked audio.");
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                }
                String metaTitle = "";
                String metaArtist = "";
                String metaAlbum = "";
                int metaDurMs = 0;
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(staged.getAbsolutePath());
                    String t = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                    String a = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                    String al = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
                    String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (t != null) metaTitle = t.trim();
                    if (a != null) metaArtist = a.trim();
                    if (al != null) metaAlbum = al.trim();
                    if (d != null && !d.trim().isEmpty()) {
                        try {
                            metaDurMs = Integer.parseInt(d.trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                } catch (RuntimeException ignored) {
                } finally {
                    try {
                        mmr.release();
                    } catch (IOException | RuntimeException ignored) {
                    }
                }
                if (uploadLibrary != null) {
                    savedSong = uploadLibrary.addUpload(
                        staged, displayName, metaTitle, metaArtist, metaAlbum, metaDurMs);
                    if (savedSong != null) {
                        uploadData = uploadLibrary.load();
                    }
                }
            } catch (IOException | RuntimeException ignored) {
            } finally {
                if (staged != null && staged.exists()) staged.delete();
            }
            final UploadLibrary.UploadedSong uploaded = savedSong;
            final File persisted = uploaded != null && uploadLibrary != null
                ? uploadLibrary.audioFile(uploaded) : null;
            ui.post(() -> {
                if (isDestroyed() || isFinishing()) return;
                refreshLibraryScreen();
                if (generation != audioImportGeneration || session != null) return;
                if (uploaded != null && persisted != null && persisted.isFile()) {
                    loadUploadedIntoPlayer(uploaded, persisted, false);
                } else {
                    status.setText("Couldn’t save this recording to your Library. Try choosing it again.");
                }
            });
        });
    }

    private void toggleListening() {
        Session active = session;
        if (active != null) {
            finishSession("Stopped");
            return;
        }
        if (selected == null) return;
        startWithMic(false);
    }

    private void identifyFromPlayer() {
        if (calibrating) return;
        Session active = session;
        if (active != null && active.file != null) {
            finishSession("Switching to online identification…");
        }
        toggleOnline();
    }

    private void toggleOnline() {
        if (session != null && session.file == null) {
            finishSession("Online lookup cancelled.");
        } else if (session == null) {
            startWithMic(true);
        }
    }

    private void dismissMiniTask() {
        if (calibrating) return;
        audioImportGeneration++;
        Session active = session;
        if (active != null) {
            finishSession(active.file == null ? "Online lookup cancelled." : "Stopped.");
        }
        if (selected != null || foundTrack != null) {
            clearDownload();
            selected = null;
            foundTrack = null;
            selectedRecordingName = NO_RECORDING;
            selectedTitle = "";
            selectedArtist = "";
            selectedAlbum = "";
            selectedDurationMs = 0;
            selectedCover = null;
            mobile.setNowPlayingCover(null);
            listen.setEnabled(false);
            showTrackLabel(NO_RECORDING);
            onlineResult.setText("");
            onlineResult.setVisibility(View.GONE);
            openVideo.setVisibility(View.GONE);
            if (retryActionButton != null) retryActionButton.setVisibility(View.GONE);
            lastDownloadRetry = null;
        }
        resetLoadedLyrics();
        setLyricsVisible(false);
        status.setText(PLAYER_IDLE);
    }

    private void startWithMic(boolean identify) {
        calibrateAfterPermission = false;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            identifyAfterPermission = identify;
            requestMicPermission();
            return;
        }
        if (identify) startOnlineLookup();
        else startSession();
    }

    private void beginCalibrationWithPermission() {
        identifyAfterPermission = false;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            calibrateAfterPermission = true;
            requestMicPermission();
            return;
        }
        startSpeakerCalibration();
    }

    private void requestMicPermission() {
        new AlertDialog.Builder(this)
            .setTitle("Microphone access needed")
            .setMessage("songone uses the microphone to hear music playing nearby and match playback timing. Audio is processed live and is not stored.")
            .setPositiveButton("Continue", (d, w) ->
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION))
            .setNegativeButton("Not now", (d, w) -> {
                calibrateAfterPermission = false;
                identifyAfterPermission = false;
                pendingSearchTrack = null;
                pendingSearchDurationMs = 0;
                status.setText("Microphone permission is needed to listen to nearby music.");
            })
            .show();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (notificationPermissionRequested) return;
        if (Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionRequested = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == MIC_PERMISSION && grants.length != 0) {
            boolean cal = calibrateAfterPermission;
            boolean id = identifyAfterPermission;
            OnlineService.Track pendingSearch = pendingSearchTrack;
            int pendingSearchDur = pendingSearchDurationMs;
            calibrateAfterPermission = false;
            identifyAfterPermission = false;
            pendingSearchTrack = null;
            pendingSearchDurationMs = 0;
            if (grants[0] == PackageManager.PERMISSION_GRANTED) {
                if (cal) startSpeakerCalibration();
                else if (pendingSearch != null) syncSearchedTrack(pendingSearch, pendingSearchDur);
                else if (id) startOnlineLookup();
                else if (selected != null) startSession();
            } else {
                status.setText("Microphone permission is needed to listen to nearby music.");
                if (cal) showCalibrationStatus(status.getText());
                if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    new AlertDialog.Builder(this)
                        .setTitle("Allow microphone in Settings")
                        .setMessage("Microphone access is turned off for songone. Open Settings -> Permissions to allow microphone access.")
                        .setPositiveButton("Open settings", (d, w) -> {
                            try {
                                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", getPackageName(), null)));
                            } catch (RuntimeException ignored) {
                            }
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
                }
            }
        }
    }

    private Session startOnlineTask(String message) {
        audioImportGeneration++;
        requestNotificationPermissionIfNeeded();
        Session active = new Session(null);
        session = active;
        exportLog.setEnabled(false);
        choose.setEnabled(false);
        listen.setEnabled(false);
        calibrateSpeaker.setEnabled(false);
        openVideo.setEnabled(false);
        online.setText("Cancel online task");
        status.setText(message);
        PlaybackKeepAliveService.startOrUpdate(this, trackLabel, message);
        return active;
    }

    private void startOnlineLookup() {
        startOnlineLookup(false, fastModeEnabled
            ? "Fast concert mode · listening (2s)…"
            : "Listening for the song (2s)…", null, 0L);
    }

    private void startNextSongAutoScan(String statusMessage) {
        switchToRecognizedTrack(null, 0L, statusMessage);
    }

    private void switchToRecognizedTrack(
        OnlineService.Recognition preRecognized, long preClipStartNs, String statusMessage
    ) {
        if (isDestroyed() || isFinishing()) return;
        finishSession(statusMessage);
        foundTrack = null;
        showTrackLabel("Waiting for next song…");
        progress.setMax(100);
        progress.setProgress(0);
        resetDisplayedTime();
        onlineResult.setText("");
        onlineResult.setVisibility(View.GONE);
        openVideo.setVisibility(View.GONE);
        resetLoadedLyrics();
        if (lyricsVisible) renderLyricsNow();
        startOnlineLookup(preRecognized == null, statusMessage, preRecognized, preClipStartNs);
    }

    private void resetLoadedLyrics() {
        lyricsRequestKey = "";
        lyricsRequestDurationSec = -1;
        activeLyrics = null;
        rawFetchedLyrics = null;
        activeLyricsTranslation = null;
        lyricsStatusText = "";
    }

    private void startOnlineLookup(boolean waitForAudibleFirst, String initialMessage) {
        startOnlineLookup(waitForAudibleFirst, initialMessage, null, 0L);
    }

    private void startOnlineLookup(
        boolean waitForAudibleFirst,
        String initialMessage,
        OnlineService.Recognition preRecognized,
        long preClipStartNs
    ) {
        if (session != null) return;
        EmbeddedDownloader.warmUp(getApplicationContext());
        final boolean fast = fastModeEnabled;
        Session active = startOnlineTask(initialMessage);
        active.fastMode = fast;
        active.syncTracker.nextAttempt();
        active.syncTracker.transition(
            PlaybackTiming.SyncState.IDENTIFYING, System.nanoTime(),
            preRecognized != null ? "bg_verified_switch_start" : "online_lookup_start",
            "", active.liveLinkOpened);
        new Thread(() -> {
            PreCapture pre = null;
            final Object lookupLock = new Object();
            final short[] lookupClip = new short[MAX_LOOKUP_SAMPLES];
            final int[] filledRef = {0};
            final boolean[] lookupDone = {preRecognized != null};
            final boolean[] idleTimedOut = {false};
            final long[] lookupOriginNs = {0L};
            final AtomicReference<IOException> captureError = new AtomicReference<>();
            try {
                AudioRecord openedMic = openSyncMic(active);
                final int micRate = active.micSampleRate > 0 ? active.micSampleRate : MIC_RATE;
                pre = new PreCapture(openedMic, micRate, active.micAudioSource, active);
                active.preCapture = pre;
                final PreCapture preRef = pre;
                final boolean[] audibleStarted = {!waitForAudibleFirst};
                final long idleStartNs = System.nanoTime();
                pre.thread = new Thread(() -> {
                    short[] buffer = new short[Math.max(512, micRate / 30)];
                    LookupResampler resampler = new LookupResampler(micRate);
                    AudioTimestamp timestamp = new AudioTimestamp();
                    long frames = 0;
                    try {
                        AudioInput.Downsampler ds = new AudioInput.Downsampler(micRate);
                        while (true) {
                            Session currentOwner;
                            boolean keepGoing;
                            synchronized (preRef.handoffLock) {
                                currentOwner = preRef.owner.get();
                                keepGoing = preRef.active && currentOwner != null
                                    && currentOwner.captureActive && session == currentOwner;
                            }
                            if (!keepGoing) break;

                            int count = openedMic.read(buffer, 0, buffer.length);
                            if (count <= 0) {
                                Session owner = preRef.owner.get();
                                if (!preRef.active || owner == null || session != owner || !owner.captureActive) break;
                                if (count == 0) continue;
                                throw new IOException("Microphone recording stopped (AudioRecord " + count + ").");
                            }
                            frames += count;
                            long now = System.nanoTime();
                            long end = now;
                            boolean timestamped = false;
                            if (openedMic.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                                == AudioRecord.SUCCESS && timestamp.nanoTime > 0 && timestamp.framePosition > 0) {
                                long predicted = PlaybackTiming.captureEnd(
                                    timestamp.nanoTime, timestamp.framePosition, frames, micRate);
                                currentOwner.micTimestampRawOffsetMs = (predicted - now) / 1_000_000L;
                                long sanitized = PlaybackTiming.sanitizeMicCaptureEndNs(predicted, now);
                                if (sanitized >= 0) {
                                    end = sanitized;
                                    timestamped = true;
                                    currentOwner.micTimestampDelayMs = Math.max(0L, (now - end) / 1_000_000L);
                                }
                            }
                            synchronized (preRef.window) {
                                for (int i = 0; i < count; i++) ds.feed(buffer[i] / 32768f, preRef.window);
                                preRef.window.feed16k(buffer, count, micRate, end);
                                preRef.window.markBatch(end, timestamped);
                            }
                            if (!audibleStarted[0]) {
                                double chunkSq = 0.0;
                                for (int i = 0; i < count; i++) {
                                    double s = buffer[i] / 32768.0;
                                    chunkSq += s * s;
                                }
                                double chunkRms = Math.sqrt(chunkSq / count);
                                if (chunkRms >= 0.00018) {
                                    audibleStarted[0] = true;
                                    update(active, () -> status.setText("Listening for the song (2s)…"));
                                } else if (now - idleStartNs >= PlaybackTiming.AUTO_SCAN_IDLE_BUDGET_NS) {
                                    synchronized (lookupLock) {
                                        idleTimedOut[0] = true;
                                        lookupDone[0] = true;
                                        lookupLock.notifyAll();
                                    }
                                    break;
                                }
                            }
                            if (audibleStarted[0]) {
                                synchronized (lookupLock) {
                                    if (!lookupDone[0] && filledRef[0] < MAX_LOOKUP_SAMPLES) {
                                        if (lookupOriginNs[0] == 0L) {
                                            lookupOriginNs[0] = end - Math.round(count * 1_000_000_000.0 / micRate);
                                        }
                                        filledRef[0] = resampler.feed(
                                            buffer, count, lookupClip, filledRef[0], MAX_LOOKUP_SAMPLES);
                                        lookupLock.notifyAll();
                                    }
                                }
                            }
                        }
                    } catch (IOException | RuntimeException error) {
                        IOException micError = error instanceof IOException
                            ? (IOException) error : new IOException("Microphone recording stopped.", error);
                        preRef.micError = micError;
                        captureError.compareAndSet(null, micError);
                        synchronized (lookupLock) {
                            lookupDone[0] = true;
                            lookupLock.notifyAll();
                        }
                    } finally {
                        preRef.active = false;
                        preRef.window.wake();
                        closeMic(openedMic);
                    }
                }, "song-sync lookup mic");
                pre.thread.start();

                OnlineService.Track confirmed = preRecognized != null ? preRecognized.track : null;
                OnlineService.Track tentative = null;
                double confirmedOffsetSec = preRecognized != null ? preRecognized.offsetSeconds : Double.NaN;
                double tentativeOffsetSec = Double.NaN;
                long confirmedClipStartNs = preRecognized != null ? preClipStartNs : 0L;
                long tentativeClipStartNs = 0L;
                short[] confirmedClip = null;
                final AtomicReference<String> speculativeKey = new AtomicReference<>("");
                final AtomicReference<String> speculativeVideo = new AtomicReference<>();
                final CountDownLatch speculativeDone = new CountDownLatch(1);
                boolean speculativeStarted = false;
                final int myAttemptId = active.syncTracker.attemptId;
                final long lookupStartNs = System.nanoTime();
                final long lookupBudgetNs = fast
                    ? PlaybackTiming.FAST_LOOKUP_MAX_BUDGET_NS
                    : PlaybackTiming.LOOKUP_MAX_BUDGET_NS;
                final long lookupDeadlineNs = lookupStartNs + lookupBudgetNs;
                final int[] checkSeconds = fast ? FAST_ONLINE_CHECK_SECONDS : ONLINE_CHECK_SECONDS;
                IOException lastLookupError = null;
                boolean hadOnlineResponse = preRecognized != null;
                int candidateCount = 0;
                int errorCount = 0;
                int lastProbeEnd = 0;
                if (confirmed != null) {
                    active.recognitionPhase = RecognitionState.Phase.CONFIRMED;
                    active.syncTracker.lastIdConfidence = preRecognized.confident ? 1.0 : 0.85;
                    active.syncTracker.lastRecognitionOutcome = PlaybackTiming.RecognitionOutcome.MATCHED;
                } else {
                    active.recognitionPhase = RecognitionState.Phase.LISTENING;
                }
                for (int sec : checkSeconds) {
                    if (confirmed != null) break;
                    if (session != active || active.syncTracker.attemptId != myAttemptId) return;
                    if (System.nanoTime() >= lookupDeadlineNs) {
                        active.syncTracker.lastRecognitionOutcome = PlaybackTiming.RecognitionOutcome.TIMEOUT;
                        break;
                    }
                    int target = sec * MIC_RATE;
                    short[] snapshot = waitLookupClip(active, lookupLock, lookupClip, filledRef,
                        lookupDone, captureError, 0, target, lookupDeadlineNs);
                    if (snapshot == null || session != active || active.syncTracker.attemptId != myAttemptId) {
                        if (System.nanoTime() >= lookupDeadlineNs) {
                            active.syncTracker.lastRecognitionOutcome = PlaybackTiming.RecognitionOutcome.TIMEOUT;
                        }
                        break;
                    }
                    int actualTarget = target;
                    synchronized (lookupLock) {
                        if (filledRef[0] > target) {
                            actualTarget = Math.min(MAX_LOOKUP_SAMPLES, filledRef[0]);
                            snapshot = Arrays.copyOfRange(lookupClip, 0, actualTarget);
                        }
                    }

                    if (actualTarget - lastProbeEnd < MIC_RATE) continue;
                    lastProbeEnd = actualTarget;
                    active.syncTracker.retryCount++;
                    final boolean verifyingCandidate = tentative != null;
                    active.recognitionPhase = verifyingCandidate
                        ? RecognitionState.Phase.VERIFYING
                        : RecognitionState.Phase.IDENTIFYING;
                    int winFrom = RecognitionState.lookupWindowStart(actualTarget, MIC_RATE, fast);
                    short[] winClip = winFrom > 0 ? Arrays.copyOfRange(snapshot, winFrom, actualTarget) : snapshot;
                    final int stageSec = winClip.length / MIC_RATE;
                    update(active, () -> status.setText(
                        verifyingCandidate
                            ? "Confirming candidate (" + stageSec + "s)…"
                            : "Identifying song (" + stageSec + "s)…"));
                    long usedClipStartNs = lookupOriginNs[0] + Math.round((long) winFrom * 1_000_000_000L / MIC_RATE);
                    OnlineService.Recognition rec = null;
                    try {
                        rec = OnlineService.recognizeDetails(
                            prepareLookupClip(winClip, active.noiseFloorRms, fast),
                            () -> session == active && active.syncTracker.attemptId == myAttemptId
                                && System.nanoTime() < lookupDeadlineNs, lookupDeadlineNs);
                        hadOnlineResponse = true;
                    } catch (IOException transientErr) {
                        lastLookupError = transientErr;
                        errorCount++;
                    }
                    if (session != active || active.syncTracker.attemptId != myAttemptId) return;

                    if (rec != null && isSelfPlaybackEcho(rec, usedClipStartNs)) {
                        active.recognitionPhase = RecognitionState.Phase.LISTENING;
                        update(active, () -> status.setText("Hearing this phone’s own speaker · ignoring…"));
                        rec = null;
                    }

                    if (rec != null) {
                        candidateCount++;
                        boolean agreesWithPrevious = tentative != null && (
                            (!tentative.key.isEmpty() && !rec.track.key.isEmpty())
                                ? RecognitionState.RecognitionEvidence.agrees(
                                    tentative.key, tentativeOffsetSec, tentativeClipStartNs,
                                    rec.track.key, rec.offsetSeconds, usedClipStartNs)
                                : tentative.sameSong(rec.track));
                        boolean unofficialMix = OnlineService.isLikelyUnofficialMix(
                            rec.track.title, rec.track.artist, rec.track.album, rec.track.released);
                        if (rec.confident || (agreesWithPrevious && (!unofficialMix || stageSec >= 8))) {
                            confirmed = rec.track;
                            confirmedOffsetSec = rec.offsetSeconds;
                            confirmedClipStartNs = usedClipStartNs;
                            confirmedClip = winClip;
                            active.recognitionPhase = RecognitionState.Phase.CONFIRMED;
                            active.syncTracker.lastIdConfidence = rec.confident ? 1.0 : 0.78;
                            active.syncTracker.lastRecognitionOutcome = PlaybackTiming.RecognitionOutcome.MATCHED;
                            break;
                        }
                        if (tentative != null && !tentative.sameSong(rec.track)) {
                            active.syncTracker.lastRecognitionOutcome = PlaybackTiming.RecognitionOutcome.AMBIGUOUS;
                            active.recognitionPhase = RecognitionState.Phase.UNSURE;
                        } else {
                            active.recognitionPhase = RecognitionState.Phase.CANDIDATE_FOUND;
                        }
                        tentative = rec.track;
                        tentativeOffsetSec = rec.offsetSeconds;
                        tentativeClipStartNs = usedClipStartNs;
                        final OnlineService.Track maybe = tentative;
                        if (fast) {
                            // Speculatively pre-fetch lyrics while confirming tentative concert hit.
                            fetchLyricsAsync(
                                "track:" + maybe.key + ":" + maybe.title,
                                maybe.title, maybe.artist, maybe.album, 0, maybe.fallbackLyrics);
                        }
                        if (maybe.video == null && !speculativeStarted) {
                            speculativeStarted = true;
                            speculativeKey.set(maybe.key + ":" + maybe.title);
                            Thread videoWarm = new Thread(() -> {
                                try {
                                    if (session == active) {
                                        speculativeVideo.set(OnlineService.lookUpVideo(
                                            maybe.title, maybe.artist, maybe.key));
                                    }
                                } finally {
                                    speculativeDone.countDown();
                                }
                            }, "song-sync speculative video");
                            videoWarm.setDaemon(true);
                            videoWarm.start();
                        }
                        update(active, () -> {
                            showTrack(maybe);
                            showTrackLabel("Confirming: " + maybe.displayName());
                            progress.setProgress(0);
                            resetDisplayedTime();
                            status.setText("Confirming: " + maybe.displayName() + " (" + stageSec + "s)…");
                        });
                    } else if (sec < 8) {
                        active.recognitionPhase = RecognitionState.Phase.LISTENING;
                        final int nextSec = sec + (sec == 2 ? 1 : 2);
                        final boolean retryingAfterTimeout = lastLookupError != null && !hadOnlineResponse;
                        update(active, () -> status.setText(
                            retryingAfterTimeout
                                ? "Retrying online lookup (" + nextSec + "s)…"
                                : "Listening for the song (" + nextSec + "s)…"));
                    } else if (sec == 9 || sec == 18) {
                        active.recognitionPhase = RecognitionState.Phase.UNSURE;
                        update(active, () -> status.setText(
                            "Listening longer for quiet or slow-intro tracks…"));
                    } else if (sec >= 20) {
                        active.recognitionPhase = RecognitionState.Phase.RECHECKING;
                        update(active, () -> status.setText(
                            "Still listening for a clearer section…"));
                    }
                }
                active.syncTracker.lastLookupDurationMs = Math.max(0L, (System.nanoTime() - lookupStartNs) / 1_000_000L);

                synchronized (lookupLock) {
                    lookupDone[0] = true;
                    lookupLock.notifyAll();
                }
                if (session != active || active.syncTracker.attemptId != myAttemptId) return;
                if (confirmed == null) {
                    active.recognitionPhase = RecognitionState.Phase.NO_MATCH;
                    if (idleTimedOut[0]) return;
                    PlaybackTiming.RecognitionOutcome outcome;
                    if (tentative != null) {
                        outcome = PlaybackTiming.RecognitionOutcome.AMBIGUOUS;
                    } else if (!hadOnlineResponse && lastLookupError != null) {
                        outcome = PlaybackTiming.RecognitionOutcome.SERVICE_ERROR;
                    } else if (System.nanoTime() >= lookupDeadlineNs) {
                        outcome = PlaybackTiming.RecognitionOutcome.TIMEOUT;
                    } else {
                        outcome = PlaybackTiming.RecognitionOutcome.NO_MATCH;
                    }
                    active.syncTracker.lastRecognitionOutcome = outcome;
                    String failReason = "outcome=" + outcome.name()
                        + " probes=" + active.syncTracker.retryCount + " candidates=" + candidateCount
                        + " errors=" + errorCount + " dur_ms=" + active.syncTracker.lastLookupDurationMs
                        + (tentative == null ? "" : " candidate=" + tentative.displayName())
                        + (lastLookupError == null ? "" : " last_error=" + lastLookupError.getMessage());
                    active.syncTracker.lastRejectionReason = failReason;
                    active.syncTracker.transition(
                        PlaybackTiming.SyncState.NO_MATCH, System.nanoTime(),
                        failReason, "", active.liveLinkOpened);
                    devLogStructured("lookup_failed", "WARNING", failReason, active, System.nanoTime(), null, null,
                        active.syncTracker.lastLookupDurationMs, PlaybackTiming.SyncState.IDENTIFYING);
                    recordHistory(HistoryEntry.EventType.RECOGNITION_FAILED, null, "shazam", outcome.name(), 0.0);
                    final String uiFail;
                    if (outcome == PlaybackTiming.RecognitionOutcome.AMBIGUOUS) {
                        uiFail = "Heard a possible match. Keep the same recording playing and try again.";
                    } else if (outcome == PlaybackTiming.RecognitionOutcome.SERVICE_ERROR) {
                        uiFail = friendlyErrorMessage("Couldn’t reach song recognition. Try again.", lastLookupError);
                    } else {
                        uiFail = "No confident song match. Move closer to the source and try again.";
                    }
                    update(active, () -> finishSession(uiFail));
                    return;
                }
                if (confirmed.video == null && speculativeStarted
                    && (confirmed.key + ":" + confirmed.title).equals(speculativeKey.get())) {
                    try {
                        speculativeDone.await(250, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    String cachedVideo = speculativeVideo.get();
                    if (cachedVideo != null) {
                        confirmed = confirmed.withVideo(cachedVideo);
                    }
                }
                OnlineService.Track discovered = confirmed;
                active.discoveredTrack = discovered;
                active.lockedRecordingKey = discovered.key == null ? "" : discovered.key;
                active.identityTracker.confirm(active.lockedRecordingKey, System.currentTimeMillis());
                recordHistory(HistoryEntry.EventType.RECOGNIZED, discovered, "shazam",
                    active.syncTracker.lastRecognitionOutcome.name(), active.syncTracker.lastIdConfidence);
                active.trackLabel = discovered.displayName();
                active.shazamOffsetSec = confirmedOffsetSec;
                active.shazamClipStartNs = confirmedClipStartNs;
                active.hqTrackTitle = discovered.title;
                active.hqTrackArtist = discovered.artist;
                final boolean hasPositionHint = RecognitionState.hasPositionHint(confirmedOffsetSec, confirmedClipStartNs);
                final boolean streamFirst = isStreamingPreview() && hasPositionHint;
                final boolean verifyAgainstHint = hasPositionHint && (streamFirst || confirmedOffsetSec >= 0.0);
                if (isStreamingPreview() && !streamFirst) {
                    devLog("stream_skipped", "No usable song position from recognition (offset_sec=" + confirmedOffsetSec + ")",
                        active, System.nanoTime(), null, null, 0L);
                }
                OnlineService.Track cachedTrack = cachedDownloadedTrack;
                File cachedFile = cachedDownloadedFile;
                boolean sameCached = cacheRecentSongsEnabled && cachedTrack != null && discovered.sameSong(cachedTrack)
                    && (!cleanModeEnabled || cachedCleanMode)
                    && cachedFile != null && cachedFile.isFile() && cachedFile.length() > 0;
                if (!sameCached) {
                    RecentAudioCache.Entry diskHit = findCachedSong(discovered);
                    if (diskHit != null) {
                        cachedFile = diskHit.file;
                        adoptCachedAudio(diskHit, discovered);
                        sameCached = true;
                    }
                }
                boolean useCached = sameCached && ((!isStreamingPreview() && !verifyAgainstHint)
                    || (cachedHasIntroShift && mayTryAudio(discovered.key, cachedHqVideoUrl)));
                if (useCached && discovered.video == null && !cachedHqVideoUrl.isEmpty()) {
                    discovered = discovered.withVideo(cachedHqVideoUrl);
                }
                final OnlineService.Track uiTrack = discovered;
                update(active, () -> {
                    showTrack(uiTrack);
                    showTrackLabel(uiTrack.displayName());
                    fetchOnlineCover(uiTrack.artwork);
                    progress.setProgress(0);
                    resetDisplayedTime();
                });
                fetchLyricsAsync(
                    "track:" + discovered.key + ":" + discovered.title,
                    discovered.title, discovered.artist, discovered.album, 0, discovered.fallbackLyrics);
                if (useCached) {
                    if (cachedHasIntroShift) {
                        active.hasPreVerifiedIntroShift = true;
                        active.preVerifiedIntroShiftMs = cachedIntroShiftMs;
                    }
                    PreCapture handedToClaim = active.preCapture;
                    if (handedToClaim != null) {
                        synchronized (handedToClaim.handoffLock) {
                            if (session == active && handedToClaim.active) {
                                handedToClaim.handedOff = true;
                            }
                        }
                    }
                    String cachedVideo = !cachedHqVideoUrl.isEmpty()
                        ? cachedHqVideoUrl
                        : (discovered.video == null ? "" : discovered.video);
                    active.hqVideoUrl = cachedVideo;
                    devLog("reused_cache", discovered.displayName(), active, System.nanoTime(), null, null, 0L);
                    final double offsetHint = confirmedOffsetSec;
                    final long clipStart = confirmedClipStartNs;
                    final String titleCopy = discovered.title;
                    final String artistCopy = discovered.artist;
                    final String displayCopy = discovered.displayName();
                    final File resolvedCachedFile = cachedFile;
                    ui.post(() -> {
                        PreCapture handed = active.preCapture;
                        active.preCapture = null;
                        if (session != active) {
                            if (handed != null) handed.stop();
                            return;
                        }
                        downloaded = resolvedCachedFile;
                        showRecording(Uri.fromFile(resolvedCachedFile), displayCopy);
                        listen.setEnabled(true);
                        if (handed != null) {
                            startSessionWithPreCapture(handed, offsetHint, clipStart, cachedVideo, titleCopy, artistCopy);
                        } else {
                            finishSession("Cached audio ready. Keep the source playing.");
                            startWithMic(false);
                        }
                    });
                    return;
                }
                final OnlineService.Track dlTrack = discovered;
                final PreCapture lookupMic = pre;
                // Verify against the identified clip even if the source moves on during download.
                final Snapshot verifierSnapshot = pre == null ? null : pre.window.snapshotInitial(
                    4 * Matcher.RATE, QUERY_SAMPLES, TRACKING_SAMPLES);
                final boolean useRecognitionClip = confirmedClip != null && confirmedClip.length >= 4 * MIC_RATE;
                final float[] verifierAudio = useRecognitionClip
                    ? AudioInput.matchingPcm16k(confirmedClip)
                    : (verifierSnapshot == null ? null : verifierSnapshot.query);
                final long verifierStartNs = useRecognitionClip ? confirmedClipStartNs
                    : (verifierSnapshot == null ? 0L : verifierSnapshot.endNs
                        - Math.round(verifierSnapshot.query.length * 1_000_000_000.0 / Matcher.RATE));
                final double verOffsetHint = confirmedOffsetSec;
                final long verClipStartNs = confirmedClipStartNs;
                final int[] verifierRejections = new int[1];
                final java.util.Map<String, AudioInput.Decoded> verifiedDecodedByLink =
                    new java.util.concurrent.ConcurrentHashMap<>();
                final java.util.Map<String, Matcher> verifiedMatcherByLink =
                    new java.util.concurrent.ConcurrentHashMap<>();
                final java.util.Map<String, Integer> verifiedIntroShiftByLink =
                    new java.util.concurrent.ConcurrentHashMap<>();
                downloadRecording(active, discovered.displayName(), ".audio", (file, quickRecovery) -> {
                    LyricsService.Lyrics preLyrics = rawFetchedLyrics;
                    final int expectedDurationSec = preLyrics != null && preLyrics.durationSec > 0
                        ? preLyrics.durationSec : 0;
                    EmbeddedDownloader.CandidateVerifier audioVerifier = (candFile, link, versionKind, candTitle) -> {
                        if (session != active) return "reject:cancelled";
                        try {
                            AudioInput.Decoded candDecoded = AudioInput.decodeAudio(
                                this, Uri.fromFile(candFile), () -> session == active);
                            if (candDecoded.matching.length < MIN_RECORDING_SAMPLES) {
                                return "reject:too_short";
                            }
                            if (AudioInput.detectAnomalousRepeat(candDecoded.matching)) {
                                return "reject:duplicated_audio_segments";
                            }
                            LyricsService.Lyrics liveLrc = rawFetchedLyrics;
                            int activeExpectedDur = liveLrc != null && liveLrc.durationSec > 0
                                ? liveLrc.durationSec : expectedDurationSec;
                            if (activeExpectedDur >= 120
                                && candDecoded.durationMs() < activeExpectedDur * 580L
                                && verifierRejections[0] < 3) {
                                verifierRejections[0]++;
                                String rej = link + " -> duration_too_short:" + (candDecoded.durationMs() / 1000)
                                    + "s_vs_" + activeExpectedDur + "s";
                                active.syncTracker.lastRejectionReason = rej;
                                devLogStructured("candidate_rejected", "WARNING", rej, active,
                                    System.nanoTime(), null, 0.0, 0L, null);
                                return "reject:duration_too_short";
                            }
                            if (activeExpectedDur >= 120
                                && ("movie_version".equals(versionKind) || "music_video".equals(versionKind))
                                && candDecoded.durationMs() > activeExpectedDur * 1250L
                                && verifierRejections[0] < 2) {
                                verifierRejections[0]++;
                                String rej = link + " -> music_video_longer_than_studio:"
                                    + (candDecoded.durationMs() / 1000) + "s_vs_" + activeExpectedDur + "s";
                                active.syncTracker.lastRejectionReason = rej;
                                devLogStructured("candidate_rejected", "WARNING", rej, active,
                                    System.nanoTime(), null, 0.0, 0L, null);
                                return "reject:music_video_longer_than_studio";
                            }
                            Matcher candMatcher = new Matcher(candDecoded.matching);
                            float[] captured = verifierAudio;
                            long capturedFromNs = verifierStartNs;
                            if ((captured == null || captured.length < 4 * Matcher.RATE) && lookupMic != null) {
                                Snapshot fresh = lookupMic.window.snapshotInitial(
                                    4 * Matcher.RATE, QUERY_SAMPLES, TRACKING_SAMPLES);
                                if (fresh != null) {
                                    captured = fresh.query;
                                    capturedFromNs = clipStartNs(fresh);
                                }
                            }
                            double rawAlignedHint = verOffsetHint;
                            if (hasPositionHint && capturedFromNs > 0L) {
                                rawAlignedHint += (capturedFromNs - verClipStartNs) / 1_000_000_000.0;
                            }
                            if (hasPositionHint && captured != null && rawAlignedHint < 0.0) {
                                int preRoll = PlaybackTiming.samplesBeforeTrackStart(
                                    rawAlignedHint * 1000.0, captured.length, Matcher.RATE);
                                if (captured.length - preRoll >= 3 * Matcher.RATE) {
                                    captured = Arrays.copyOfRange(captured, preRoll, captured.length);
                                    rawAlignedHint += preRoll / (double) Matcher.RATE;
                                }
                            }
                            double alignedHint = Double.isFinite(rawAlignedHint) && rawAlignedHint >= -15.0
                                ? Math.max(0.0, rawAlignedHint) : Double.NaN;
                            Matcher.VersionVerdict verdict = candMatcher.verifyCandidateAudio(
                                captured, alignedHint, versionKind);
                            if (!streamFirst && hasPositionHint && "MISMATCH_AUDIO".equals(verdict.status)
                                && captured != null && captured.length >= 4 * Matcher.RATE
                                && Double.isFinite(alignedHint)) {
                                float[] section = captured.length > 6 * Matcher.RATE
                                    ? java.util.Arrays.copyOf(captured, 6 * Matcher.RATE) : captured;
                                Matcher.Hit hit = candMatcher.trackHintedSections(section,
                                    (int) Math.round(alignedHint * Matcher.RATE), 0, "hint");
                                if (hit != null) {
                                    verdict = new Matcher.VersionVerdict(true, "VERIFIED", hit.method,
                                        hit.start, hit.score, 0.0, false);
                                }
                            }
                            double micDbfs = AudioInput.captureDbfs(captured);
                            devLog("candidate_audio", String.format(Locale.ROOT,
                                "%s %s %s mic_dbfs=%.1f", link, verdict.status, verdict.reason, micDbfs),
                                active, System.nanoTime(), null, verdict.score, 0L);
                            boolean longTrack = candDecoded.matching.length > 420 * Matcher.RATE;
                            double minSectionScore = longTrack ? 0.65 : 0.55;
                            boolean provableMismatch = ("MISMATCH_TEMPO".equals(verdict.status) && verdict.score >= 0.40)
                                || ("MISMATCH_SECTION".equals(verdict.status) && verdict.score >= minSectionScore);
                            boolean noMatchWithUsableAudio = verifyAgainstHint && rawAlignedHint >= 0.0
                                && "MISMATCH_AUDIO".equals(verdict.status)
                                && active.syncTracker.lastIdConfidence >= 0.95
                                && captured != null && captured.length >= 4 * Matcher.RATE && micDbfs >= -54.0
                                && Matcher.evaluateSignal(captured, Matcher.RATE).usable;
                            if (!verdict.compatible && (noMatchWithUsableAudio
                                || (provableMismatch && verifierRejections[0] < 3))) {
                                verifierRejections[0]++;
                                if (verifyAgainstHint) rememberRejectedAudio(dlTrack.key, link);
                                String rej = link + " -> " + verdict.status + ":" + verdict.reason;
                                active.syncTracker.lastRejectionReason = rej;
                                devLogStructured("candidate_rejected", "WARNING", rej, active,
                                    System.nanoTime(), null, verdict.score, 0L, null);
                                return "reject:" + verdict.reason;
                            }
                            if (link != null) {
                                verifiedDecodedByLink.put(link, candDecoded);
                                verifiedMatcherByLink.put(link, candMatcher);
                                if (verdict.compatible && !verdict.ambiguousPosition
                                    && Double.isFinite(rawAlignedHint) && rawAlignedHint >= -15.0) {
                                    int estIntroShift = (int) Math.round(
                                        rawAlignedHint * 1000.0 - verdict.offsetSample * 1000.0 / Matcher.RATE);
                                    if (Math.abs(estIntroShift) <= 90_000) {
                                        verifiedIntroShiftByLink.put(link, estIntroShift);
                                    }
                                }
                            }
                            active.syncTracker.versionKind = versionKind;
                            active.syncTracker.versionStatus = verdict.compatible
                                ? (verdict.ambiguousPosition
                                    ? PlaybackTiming.VersionStatus.AMBIGUOUS
                                    : PlaybackTiming.VersionStatus.VERIFIED)
                                : PlaybackTiming.VersionStatus.AMBIGUOUS;
                        } catch (IOException | RuntimeException error) {
                            return "reject:could_not_decode_audio";
                        }
                        return "ok";
                    };
                    final boolean cleanOnly = cleanModeEnabled;
                    final boolean trackIsExplicit = cleanOnly && (dlTrack.explicit
                        || LyricsService.containsProfanity(dlTrack.fallbackLyrics)
                        || OnlineService.isTrackExplicitLookup(dlTrack.title, dlTrack.artist));
                    active.cleanMode = cleanOnly;
                    active.trackIsExplicit = trackIsExplicit;
                    LyricsService.Lyrics hintedLyrics = rawFetchedLyrics;
                    if (!fast && hintedLyrics == null && "loading".equals(lyricsStatusText)) {
                        long waitDeadlineNs = System.nanoTime() + 1_200_000_000L;
                        while (session == active && rawFetchedLyrics == null
                            && "loading".equals(lyricsStatusText) && System.nanoTime() < waitDeadlineNs) {
                            try {
                                Thread.sleep(60L);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        hintedLyrics = rawFetchedLyrics;
                    }
                    int resolvedExpectedDur = hintedLyrics != null && hintedLyrics.durationSec > 0
                        ? hintedLyrics.durationSec : expectedDurationSec;
                    boolean shortTrackHint = active.shortTrack
                        || (hintedLyrics != null && hintedLyrics.durationSec > 0
                            && PlaybackTiming.isShortTrack(hintedLyrics.durationSec * 1000));
                    if (shortTrackHint) active.shortTrack = true;
                    final PreparedStream[] streamResult = {null};
                    final boolean[] acceptingStream = {true};
                    EmbeddedDownloader.StreamVerifier streamVerifier = !streamFirst ? null : (link, source) -> {
                        PreparedStream candidate = prepareStream(active, lookupMic, source, link,
                            verOffsetHint, verClipStartNs);
                        if (candidate == null) return false;
                        synchronized (streamResult) {
                            if (!acceptingStream[0]) {
                                candidate.stream.close();
                                return false;
                            }
                            streamResult[0] = candidate;
                            return true;
                        }
                    };
                    String video = null;
                    try {
                        video = EmbeddedDownloader.fetch(this, dlTrack, file, () -> session == active,
                            message -> update(active, () -> status.setText(message)),
                            dlTrack.video != null ? null : () -> {
                                if (session != active) return null;
                                String found = OnlineService.lookUpVideo(
                                    dlTrack.title, dlTrack.artist, dlTrack.key);
                                if (found != null && session == active) {
                                    update(active, () -> {
                                        if (session == active && isSameLockedRecording(active, dlTrack)
                                            && (foundTrack == null || (foundTrack.sameSong(dlTrack) && foundTrack.video == null))) {
                                            showTrack(dlTrack.withVideo(found));
                                        }
                                    });
                                }
                                return found;
                            }, audioVerifier, cleanOnly, trackIsExplicit, fast, shortTrackHint,
                            resolvedExpectedDur, streamVerifier,
                            verifyAgainstHint ? link -> mayTryAudio(dlTrack.key, link) : null, quickRecovery,
                            timings -> devLog("fetch_timings", timings, active, System.nanoTime(), null, null, 0L));
                    } finally {
                        synchronized (streamResult) {
                            acceptingStream[0] = false;
                            PreparedStream prepared = streamResult[0];
                            if (prepared != null) {
                                if (video != null && file.length() == 0 && session == active) {
                                    active.preparedStream = prepared;
                                } else {
                                    prepared.stream.close();
                                }
                            }
                        }
                    }
                    if (active.preparedStream != null) return;
                    if (video != null && session == active && isSameLockedRecording(active, dlTrack)) {
                        final String selectedVideo = video;
                        active.hqVideoUrl = video;
                        active.preDecoded = verifiedDecodedByLink.get(video);
                        active.preMatcher = verifiedMatcherByLink.get(video);
                        Integer preShift = verifiedIntroShiftByLink.get(video);
                        if (preShift != null) {
                            active.preVerifiedIntroShiftMs = preShift.intValue();
                            active.hasPreVerifiedIntroShift = true;
                        }
                        update(active, () -> {
                            if (session == active && isSameLockedRecording(active, dlTrack)) {
                                showTrack(dlTrack.withVideo(selectedVideo));
                            }
                        });
                    }
                    verifiedDecodedByLink.clear();
                    verifiedMatcherByLink.clear();
                    verifiedIntroShiftByLink.clear();
                }, this::startOnlineLookup);
            } catch (IOException | RuntimeException error) {
                devLog("lookup_error", error.getMessage(), active, System.nanoTime(), null, null, 0L);
                update(active, () -> finishSession(friendlyErrorMessage(
                    "Couldn’t identify the song. Check your connection and try again.", error)));
            } finally {
                synchronized (lookupLock) {
                    lookupDone[0] = true;
                    lookupLock.notifyAll();
                }
                if (idleTimedOut[0] && session == active) {
                    update(active, () -> finishSession("No next song detected."));
                }
                if (pre != null) {
                    boolean keepForSession;
                    synchronized (pre.handoffLock) {
                        keepForSession = pre.handedOff || pre.owner.get() != active;
                    }
                    if (!keepForSession) pre.stop();
                }
            }
        }, "song-sync online lookup").start();
    }

    private short[] waitLookupClip(
        Session active, Object lock, short[] clip, int[] filledRef, boolean[] stopped,
        AtomicReference<IOException> errorRef, int from, int to, long deadlineNs
    ) throws IOException {
        synchronized (lock) {
            while (session == active && !stopped[0] && filledRef[0] < to
                && System.nanoTime() < deadlineNs) {
                try {
                    lock.wait(200);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            IOException err = errorRef.get();
            if (err != null && filledRef[0] < to) throw err;
            if (session != active || filledRef[0] < to) return null;
            return Arrays.copyOfRange(clip, from, to);
        }
    }

    private boolean isStreamingPreview() {
        String packageName = getPackageName();
        return "org.songsync.mobile.streaming".equals(packageName)
            || "org.songsync.mobile.streaming.qa".equals(packageName);
    }

    private static final class RejectedAudio {
        final String trackKey;
        final String video;
        final long whenNs;

        RejectedAudio(String trackKey, String video, long whenNs) {
            this.trackKey = trackKey;
            this.video = video;
            this.whenNs = whenNs;
        }
    }

    private void rememberRejectedAudio(String trackKey, String video) {
        if (trackKey == null || trackKey.isEmpty() || video == null || video.isEmpty()) return;
        synchronized (rejectedAudio) {
            if (rejectedAudio.size() >= 12) rejectedAudio.removeFirst();
            rejectedAudio.addLast(new RejectedAudio(trackKey, video, System.nanoTime()));
        }
    }

    private boolean mayTryAudio(String trackKey, String video) {
        long now = System.nanoTime();
        synchronized (rejectedAudio) {
            rejectedAudio.removeIf(entry -> now - entry.whenNs > 180_000_000_000L);
            for (RejectedAudio entry : rejectedAudio) {
                if (entry.trackKey.equals(trackKey) && entry.video.equals(video)) return false;
            }
        }
        return true;
    }

    private static final class PreparedStream {
        final AudioInput.Stream stream;
        final AudioInput.Decoded audio;
        final Matcher matcher;
        final Observation observation;

        PreparedStream(AudioInput.Stream stream, AudioInput.Decoded audio, Matcher matcher, Observation observation) {
            this.stream = stream;
            this.audio = audio;
            this.matcher = matcher;
            this.observation = observation;
        }
    }

    private static long clipStartNs(Snapshot snapshot) {
        return snapshot.endNs - Math.round(snapshot.query.length * 1_000_000_000.0 / Matcher.RATE);
    }

    private PreparedStream prepareStream(
        Session lookup, PreCapture mic, HttpRangeAudioSource source, String video, double offsetSec, long hintStartNs
    ) {
        long now = System.nanoTime();
        if (mic == null || !mic.active || session != lookup) {
            source.close();
            return null;
        }
        int estimatedMs = (int) Math.max(0L, Math.round(PlaybackTiming.positionAt(offsetSec * 1000.0, hintStartNs, 1, now)));
        devLog("stream_candidate", video + " · recognition_offset_sec=" + offsetSec + " projected_ms=" + estimatedMs,
            lookup, now, null, null, 0L);
        update(lookup, () -> status.setText("Buffering audio at the detected position…"));
        AudioInput.Stream stream = new AudioInput.Stream(source, Math.max(0L, (estimatedMs - 11_000L) * 1000L));
        boolean accepted = false;
        try {
            long deadlineNs = now + 6_000_000_000L;
            AudioInput.Decoded audio = stream.awaitBuffer(estimatedMs + 4500, deadlineNs,
                () -> session == lookup && mic.active);
            if (session != lookup || !mic.active) return null;
            if (audio == null) throw new IOException("The first audio buffer timed out while " + stream.phase + ".");
            int minQuery = 4 * Matcher.RATE;
            long enoughAudioNs = hintStartNs + Math.round((4.0 - offsetSec) * 1_000_000_000L);
            Snapshot snap;
            while (true) {
                if (session != lookup || !mic.active) return null;
                snap = mic.window.snapshotInitial(minQuery, 6 * Matcher.RATE, TRACKING_SAMPLES);
                if (snap != null && snap.endNs >= enoughAudioNs) break;
                if (System.nanoTime() >= deadlineNs) {
                    throw new IOException("Not enough microphone audio after the start of the song.");
                }
                mic.window.waitForUpdate(50L);
            }
            long queryStartNs = clipStartNs(snap);
            double hintedMs = PlaybackTiming.positionAt(offsetSec * 1000.0, hintStartNs, 1, queryStartNs);
            int preRoll = PlaybackTiming.samplesBeforeTrackStart(hintedMs, snap.query.length, Matcher.RATE);
            float[] query = snap.query;
            if (preRoll > 0) {
                query = Arrays.copyOfRange(query, preRoll, query.length);
                long preRollNs = Math.round(preRoll * 1_000_000_000.0 / Matcher.RATE);
                queryStartNs += preRollNs;
                hintedMs += preRollNs / 1_000_000.0;
            }
            Matcher matcher = new Matcher(audio.matching);
            Matcher.Hit hit = AudioInput.findStreamingLock(audio, matcher, query, hintedMs / 1000.0);
            if (hit == null) {
                throw new IOException(String.format(Locale.ROOT,
                    "No alignment in the initial buffer (hint_ms=%.0f buffer_end_ms=%d mic_dbfs=%.1f).",
                    hintedMs, audio.bufferedEndMs(), AudioInput.captureDbfs(query)));
            }
            Observation observation = new Observation(hit.start, queryStartNs, snap.endNs,
                hit.score, snap.timestamped, hit.method);
            AudioInput.Decoded buffered = stream.audio;
            if (buffered == null || !AudioInput.hasStreamingHeadroom(buffered, observation.millisecondsAt(System.nanoTime()))) {
                throw new IOException("The verified position moved past the available buffer.");
            }
            accepted = true;
            devLog("stream_ready", "buffered_to_ms=" + buffered.bufferedEndMs()
                + " duration_ms=" + buffered.durationMs() + " transfer_complete=" + stream.done,
                lookup, System.nanoTime(), null, hit.score, (System.nanoTime() - now) / 1_000_000L);
            return new PreparedStream(stream, audio, matcher, observation);
        } catch (IOException | RuntimeException error) {
            devLog("stream_fallback", video + " · " + error.getMessage(), lookup, System.nanoTime(), null, null,
                (System.nanoTime() - now) / 1_000_000L);
            return null;
        } finally {
            if (!accepted) stream.close();
        }
    }

    private void handoffStream(Session lookup, PreparedStream prepared) {
        PreCapture mic = lookup.preCapture;
        if (mic == null) {
            prepared.stream.close();
            return;
        }
        synchronized (mic.handoffLock) {
            if (session != lookup || !mic.active) {
                prepared.stream.close();
                return;
            }
            mic.handedOff = true;
        }
        ui.post(() -> {
            if (session != lookup) {
                prepared.stream.close();
                return;
            }
            lookup.preCapture = null;
            startSessionWithPreCapture(mic, lookup.shazamOffsetSec, lookup.shazamClipStartNs, null,
                lookup.hqTrackTitle, lookup.hqTrackArtist, prepared.stream, prepared.audio,
                prepared.matcher, prepared.observation);
        });
    }

    private static short[] prepareLookupClip(short[] raw) {
        return RecognitionState.prepareLookupClip(raw, 0.0);
    }

    private static short[] prepareLookupClip(short[] raw, double noiseFloorRms) {
        return RecognitionState.prepareLookupClip(raw, noiseFloorRms);
    }

    private static short[] prepareLookupClip(short[] raw, double noiseFloorRms, boolean concertFilter) {
        return concertFilter
            ? RecognitionState.prepareSmartFastLookupClip(raw, noiseFloorRms)
            : RecognitionState.prepareLookupClip(raw, noiseFloorRms);
    }

    private static boolean isSameLockedRecording(Session active, OnlineService.Track candidate) {
        if (active == null || candidate == null) return false;
        String locked = active.lockedRecordingKey;
        if (locked != null && !locked.isEmpty()) {
            return locked.equals(candidate.key);
        }
        return active.discoveredTrack == null || active.discoveredTrack.sameSong(candidate);
    }

    private static String effectiveLockKey(Session active) {
        if (active == null) return "";
        if (active.lockedRecordingKey != null && !active.lockedRecordingKey.isEmpty()) {
            return active.lockedRecordingKey;
        }
        if (active.discoveredTrack != null && active.discoveredTrack.key != null
            && !active.discoveredTrack.key.isEmpty()) {
            return active.discoveredTrack.key;
        }
        if (active.trackLabel != null && !active.trackLabel.isEmpty()
            && !NO_RECORDING.equals(active.trackLabel)
            && !"Waiting for next song…".equals(active.trackLabel)) {
            return "local:" + active.trackLabel;
        }
        return "";
    }

    private boolean isSelfPlaybackEcho(OnlineService.Recognition rec, long clipStartNs) {
        PcmPlayer player = pcmPlayer;
        Session cur = session;
        if (!started || player == null || cur == null || rec == null) return false;
        boolean speaker = SpeakerSync.isBuiltInSpeakerLabel(player.routedOutputDevice);
        boolean playing = !cur.paused && !cur.sourcePaused;
        double localPosAtClipStart = player.positionMs() - Math.max(0L, (System.nanoTime() - clipStartNs) / 1_000_000.0);
        String localKey = cur.lockedRecordingKey != null && !cur.lockedRecordingKey.isEmpty()
            ? cur.lockedRecordingKey
            : (cur.discoveredTrack != null ? cur.discoveredTrack.key : "");
        if (SelfPlaybackGuard.isLikelySelfEcho(
            rec.track.key, localKey, rec.offsetSeconds * 1000.0,
            localPosAtClipStart, speaker, playing)) {
            return true;
        }
        if (cur.discoveredTrack != null && cur.discoveredTrack.sameSong(rec.track)) {
            return SelfPlaybackGuard.isLikelySelfEcho(
                "same", "same", rec.offsetSeconds * 1000.0,
                localPosAtClipStart, speaker, playing);
        }
        return false;
    }

    private void showTrack(OnlineService.Track track) {
        foundTrack = track;
        onlineResult.setText(track.displayName());
        onlineResult.setVisibility(android.view.View.VISIBLE);
        openVideo.setVisibility(android.view.View.VISIBLE);
        openVideo.setText(track.video == null ? "Search YouTube" : "Open YouTube");
        refreshUiStatus();
    }

    private static final class LookupResampler {
        private final double ratio;
        private final boolean applyLowpass;
        private final double hpB0, hpB1, hpB2, hpA1, hpA2;
        private final double lpB0, lpB1, lpB2, lpA1, lpA2;
        private double hpZ1, hpZ2;
        private double lpZ1, lpZ2;
        private double phase;
        private double sum;
        private int count;

        LookupResampler(int inputRate) {
            this.ratio = Math.max(1.0, (double) inputRate / MIC_RATE);
            double sqrt2 = Math.sqrt(2.0);
            double wh = Math.tan(Math.PI * 90.0 / Math.max(inputRate, 16000));
            double nh = 1.0 / (1.0 + sqrt2 * wh + wh * wh);
            hpB0 = nh;
            hpB1 = -2.0 * nh;
            hpB2 = nh;
            hpA1 = 2.0 * (wh * wh - 1.0) * nh;
            hpA2 = (1.0 - sqrt2 * wh + wh * wh) * nh;

            this.applyLowpass = inputRate > MIC_RATE + 100;
            double wl = Math.tan(Math.PI * 7200.0 / Math.max(inputRate, 16000));
            double nl = 1.0 / (1.0 + sqrt2 * wl + wl * wl);
            lpB0 = wl * wl * nl;
            lpB1 = 2.0 * lpB0;
            lpB2 = lpB0;
            lpA1 = 2.0 * (wl * wl - 1.0) * nl;
            lpA2 = (1.0 - sqrt2 * wl + wl * wl) * nl;
        }

        int feed(short[] in, int inLen, short[] out, int outOffset, int outLimit) {
            for (int i = 0; i < inLen && outOffset < outLimit; i++) {
                double x = in[i];
                double y = hpB0 * x + hpZ1;
                hpZ1 = hpB1 * x - hpA1 * y + hpZ2;
                hpZ2 = hpB2 * x - hpA2 * y;
                if (applyLowpass) {
                    double z = lpB0 * y + lpZ1;
                    lpZ1 = lpB1 * y - lpA1 * z + lpZ2;
                    lpZ2 = lpB2 * y - lpA2 * z;
                    y = z;
                }
                sum += y;
                count++;
                phase += 1.0;
                if (phase >= ratio) {
                    phase -= ratio;
                    long sample = Math.round(sum / count);
                    out[outOffset++] = (short) Math.max(-32768, Math.min(32767, sample));
                    sum = 0;
                    count = 0;
                }
            }
            return outOffset;
        }
    }

    private void openVideo() {
        if (foundTrack == null) return;
        String link = foundTrack.video;
        if (link == null) {
            try {
                String q = foundTrack.artist + " " + foundTrack.title
                    + (cleanModeEnabled ? " clean version" : "");
                link = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8");
            } catch (IOException error) {
                status.setText("Couldn’t open this search.");
                return;
            }
        }
        Session active = session;
        if (active != null) {
            long now = System.nanoTime();
            active.liveLinkOpened = true;
            active.syncTracker.onPlaybackStarted(
                active.trackLabel.isEmpty() ? foundTrack.displayName() : active.trackLabel,
                now, true);
            devLog("live_link_opened", link, active, now, null, null, 0L);
            status.setText("Live link opened · sync unverified");
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)));
        } catch (RuntimeException error) {
            status.setText("No browser could open the video.");
        }
    }

    private void syncSearchedTrack(OnlineService.Track picked, int durationMs) {
        syncTrackDownload(picked, durationMs, PlaybackTiming.isShortTrack(durationMs));
    }

    private void syncTrackDownload(
        OnlineService.Track picked, int durationMs, boolean shortTrackHint
    ) {
        if (picked == null || calibrating) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSearchTrack = picked;
            pendingSearchDurationMs = durationMs;
            identifyAfterPermission = false;
            calibrateAfterPermission = false;
            requestMicPermission();
            return;
        }
        if (session != null) finishSession("Switching song…");
        OnlineService.Track cachedTrack = cachedDownloadedTrack;
        File cachedFile = cachedDownloadedFile;
        boolean sameCached = cacheRecentSongsEnabled && cachedTrack != null && picked.sameSong(cachedTrack)
            && (!cleanModeEnabled || cachedCleanMode)
            && cachedFile != null && cachedFile.isFile() && cachedFile.length() > 0;
        if (!sameCached) {
            RecentAudioCache.Entry diskHit = findCachedSong(picked);
            if (diskHit != null) {
                cachedFile = diskHit.file;
                adoptCachedAudio(diskHit, picked);
                sameCached = true;
            }
        }
        showTrack(picked);
        showTrackLabel(picked.displayName());
        foundTrack = picked;
        fetchOnlineCover(picked.artwork);
        progress.setProgress(0);
        resetDisplayedTime();
        int searchDurSec = durationMs > 0 ? Math.max(0, (int) Math.round(durationMs / 1000.0)) : 0;
        fetchLyricsAsync(
            "track:" + picked.key + ":" + picked.title + ":" + searchDurSec,
            picked.title, picked.artist, picked.album, searchDurSec, picked.fallbackLyrics);
        if (sameCached) {
            downloaded = cachedFile;
            showRecording(Uri.fromFile(cachedFile), picked.displayName());
            listen.setEnabled(true);
            foundTrack = picked;
            startSession();
            Session startedSess = session;
            if (startedSess != null) {
                startedSess.discoveredTrack = picked;
                startedSess.lockedRecordingKey = picked.key == null ? "" : picked.key;
                if (cachedHasIntroShift && Math.abs(cachedIntroShiftMs) >= 1500) {
                    startedSess.hasPreVerifiedIntroShift = true;
                    startedSess.preVerifiedIntroShiftMs = cachedIntroShiftMs;
                }
                String key = effectiveLockKey(startedSess);
                if (!key.isEmpty()) startedSess.identityTracker.confirm(key, System.currentTimeMillis());
            }
            return;
        }
        EmbeddedDownloader.warmUp(getApplicationContext());
        Session active = startOnlineTask("Downloading “" + picked.title + "”…");
        active.fastMode = fastModeEnabled;
        active.shortTrack = shortTrackHint;
        active.discoveredTrack = picked;
        active.trackLabel = picked.displayName();
        active.lockedRecordingKey = picked.key == null ? "" : picked.key;
        String initKey = effectiveLockKey(active);
        if (!initKey.isEmpty()) {
            active.identityTracker.confirm(initKey, System.currentTimeMillis());
        }
        new Thread(() -> downloadRecording(active, picked.displayName(), ".audio", (file, quickRecovery) -> {
            boolean cleanOnly = cleanModeEnabled;
            boolean trackIsExplicit = cleanOnly && (picked.explicit
                || LyricsService.containsProfanity(picked.fallbackLyrics)
                || OnlineService.isTrackExplicitLookup(picked.title, picked.artist));
            active.cleanMode = cleanOnly;
            active.trackIsExplicit = trackIsExplicit;
            LyricsService.Lyrics hintedLyrics = rawFetchedLyrics;
            int expectedDur = searchDurSec > 0 ? searchDurSec
                : (hintedLyrics != null && hintedLyrics.durationSec > 0 ? hintedLyrics.durationSec : 0);
            String video = EmbeddedDownloader.fetch(
                this, picked, file, () -> session == active,
                stage -> update(active, () -> status.setText(stage)),
                null, null, cleanOnly, trackIsExplicit, active.fastMode, active.shortTrack, expectedDur,
                null, null, quickRecovery,
                timings -> devLog("fetch_timings", timings, active, System.nanoTime(), null, null, 0L));
            if (video != null) {
                active.hqVideoUrl = video;
                active.discoveredTrack = picked.withVideo(video);
            }
            active.hqTrackTitle = picked.title;
            active.hqTrackArtist = picked.artist;
        }, () -> syncTrackDownload(picked, durationMs, shortTrackHint)), "song-sync search download").start();
    }

    private interface Transfer {
        void get(File target, boolean quickRecovery) throws IOException;
    }

    private void downloadRecording(
        Session active, String title, String suffix, Transfer transfer, Runnable retryAction
    ) {
        lastDownloadRetry = null;
        if (retryActionButton != null) ui.post(() -> retryActionButton.setVisibility(View.GONE));
        final File[] holder = new File[1];
        try {
            int retryLimit = (fastModeEnabled || active.fastMode || active.shortTrack)
                ? 3 : DownloadRetry.MAX_ATTEMPTS;
            long transferStartNs = System.nanoTime();
            DownloadRetry.runWithRetry(retryLimit, () -> session == active, attempt -> {
                if (holder[0] != null) {
                    holder[0].delete();
                    holder[0] = null;
                }
                File f = File.createTempFile("song-sync-", suffix, getCacheDir());
                holder[0] = f;
                transfer.get(f, attempt > 1);
            }, (failedAttempt, maxAttempts, delayMs, err) -> {
                if (delayMs == 0L) {
                    devLog("download_retry", err.getMessage(), active, System.nanoTime(), null, null, 0L);
                }
                String waitMsg = delayMs == 0L ? "Trying a fresh audio connection…" : isNetworkConnected()
                    ? "Download stalled · retrying (" + (failedAttempt + 1) + "/" + maxAttempts
                        + ") in " + Math.max(1, Math.round(delayMs / 1000.0)) + "s…"
                    : "Waiting for connection… (retry " + (failedAttempt + 1) + "/" + maxAttempts + ")";
                update(active, () -> status.setText(waitMsg));
            });
            PreparedStream preparedStream = active.preparedStream;
            active.preparedStream = null;
            if (preparedStream != null) {
                if (session == active) handoffStream(active, preparedStream);
                else preparedStream.stream.close();
                return;
            }
            if (session != active || holder[0] == null) return;
            long transferEndNs = System.nanoTime();
            devLog("download_ready", active.hqVideoUrl, active, transferEndNs, null, null,
                (transferEndNs - transferStartNs) / 1_000_000L);
            File completed = holder[0];
            PreCapture handedToClaim = active.preCapture;
            if (handedToClaim != null) {
                synchronized (handedToClaim.handoffLock) {
                    if (session == active && handedToClaim.active) {
                        handedToClaim.handedOff = true;
                    }
                }
            }
            ui.post(() -> {
                PreCapture handed = active.preCapture;
                active.preCapture = null;
                if (session != active) {
                    completed.delete();
                    if (handed != null) handed.stop();
                    return;
                }
                double hintOffset = active.shazamOffsetSec;
                long hintStartNs = active.shazamClipStartNs;
                String hqUrl = active.hqVideoUrl;
                String hqTitle = active.hqTrackTitle;
                String hqArtist = active.hqTrackArtist;
                OnlineService.Track doneTrack = active.discoveredTrack;
                AudioInput.Decoded reusedDecoded = active.preDecoded;
                Matcher reusedMatcher = active.preMatcher;
                boolean reusedHasShift = active.hasPreVerifiedIntroShift;
                int reusedIntroShift = active.preVerifiedIntroShiftMs;
                clearDownload();
                File activeFile = completed;
                if (cacheRecentSongsEnabled && recentAudioCache != null && doneTrack != null) {
                    RecentAudioCache.Entry stored = recentAudioCache.put(
                        doneTrack.key, doneTrack.title, doneTrack.artist, active.cleanMode,
                        hqUrl, reusedHasShift, reusedIntroShift, completed);
                    if (stored != null && stored.file != null && stored.file.isFile()) {
                        if (!stored.file.equals(completed)) completed.delete();
                        activeFile = stored.file;
                    }
                    downloaded = activeFile;
                    cachedDownloadedFile = activeFile;
                    cachedDownloadedTrack = doneTrack;
                    cachedCleanMode = active.cleanMode;
                    cachedDecoded = reusedDecoded;
                    cachedMatcher = reusedMatcher;
                    cachedHasIntroShift = reusedHasShift;
                    cachedIntroShiftMs = reusedIntroShift;
                    cachedHqVideoUrl = hqUrl == null ? "" : hqUrl;
                } else {
                    downloaded = activeFile;
                    cachedDownloadedFile = null;
                    cachedDownloadedTrack = null;
                    cachedDecoded = null;
                    cachedMatcher = null;
                }
                showRecording(Uri.fromFile(activeFile), title);
                listen.setEnabled(true);
                if (handed != null) {
                    startSessionWithPreCapture(handed, hintOffset, hintStartNs, hqUrl, hqTitle, hqArtist);
                } else {
                    finishSession("Audio ready. Keep the source playing.");
                    startWithMic(false);
                }
            });
            holder[0] = null;
        } catch (IOException | RuntimeException error) {
            devLog("download_error", error.getMessage(), active, System.nanoTime(), null, null, 0L);
            final String failMsg = friendlyErrorMessage(
                "Couldn’t download this song. Try again or choose an audio file.", error);
            update(active, () -> {
                lastDownloadRetry = retryAction;
                finishSession(failMsg);
                if (retryActionButton != null) {
                    retryActionButton.setVisibility(retryAction != null ? View.VISIBLE : View.GONE);
                }
            });
        } finally {
            if (holder[0] != null) holder[0].delete();
        }
    }

    private boolean isNetworkConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private void retryLastDownload() {
        Runnable action = lastDownloadRetry;
        lastDownloadRetry = null;
        if (retryActionButton != null) retryActionButton.setVisibility(View.GONE);
        if (action != null) action.run();
    }

    private RecentAudioCache.Entry findCachedSong(OnlineService.Track track) {
        if (!cacheRecentSongsEnabled || recentAudioCache == null || track == null) return null;
        return recentAudioCache.find(track.key, track.title, track.artist, cleanModeEnabled);
    }

    private void adoptCachedAudio(RecentAudioCache.Entry entry, OnlineService.Track track) {
        cachedDecoded = null;
        cachedMatcher = null;
        cachedHqDecoded = null;
        cachedHqShiftSamples6k = 0;
        cachedHqUpgraded = false;
        cachedHqVideoUrl = entry.videoUrl;
        cachedHasIntroShift = entry.hasIntroShift;
        cachedIntroShiftMs = entry.introShiftMs;
        cachedCleanMode = entry.clean;
        cachedDownloadedTrack = track;
        cachedDownloadedFile = entry.file;
    }

    private void clearDownload() {
        if (downloaded != null && (recentAudioCache == null || !recentAudioCache.ownsFile(downloaded))) {
            downloaded.delete();
        }
        downloaded = null;
        cachedDownloadedFile = null;
        cachedDownloadedTrack = null;
        cachedDecoded = null;
        cachedMatcher = null;
        cachedHqDecoded = null;
        cachedHqShiftSamples6k = 0;
        cachedHqUpgraded = false;
        cachedHqVideoUrl = "";
        cachedHasIntroShift = false;
        cachedIntroShiftMs = 0;
    }

    private void startSession() {
        if (session != null || selected == null) return;
        if (selected != null && "file".equalsIgnoreCase(selected.getScheme())) {
            String path = selected.getPath();
            if (path == null || !new File(path).isFile() || new File(path).length() <= 0L) {
                selected = null;
                downloaded = null;
                selectedRecordingName = NO_RECORDING;
                selectedTitle = "";
                selectedArtist = "";
                selectedAlbum = "";
                selectedDurationMs = 0;
                selectedCover = null;
                listen.setEnabled(false);
                showTrackLabel(NO_RECORDING);
                status.setText("Recording file is missing. Tap Identify & sync or choose a file.");
                return;
            }
        }
        audioImportGeneration++;
        restoreSelectedRecording();
        Session active = new Session(selected, downloaded != null);
        active.fastMode = fastModeEnabled;
        active.trackLabel = trackLabel;
        OnlineService.Track knownTrack = foundTrack != null ? foundTrack : cachedDownloadedTrack;
        if (knownTrack != null && (trackLabel == null || trackLabel.equals(knownTrack.displayName()))) {
            active.discoveredTrack = knownTrack;
            if (knownTrack.key != null) active.lockedRecordingKey = knownTrack.key;
        }
        if (cachedHasIntroShift && cachedDownloadedTrack != null
            && (knownTrack == null || knownTrack.sameSong(cachedDownloadedTrack))
            && Math.abs(cachedIntroShiftMs) >= 1500) {
            active.hasPreVerifiedIntroShift = true;
            active.preVerifiedIntroShiftMs = cachedIntroShiftMs;
        }
        String initConfirmKey = effectiveLockKey(active);
        if (!initConfirmKey.isEmpty()) {
            active.identityTracker.confirm(initConfirmKey, System.currentTimeMillis());
        }
        session = active;
        configureSessionUi(active);
        new Thread(() -> capture(active, null), "song-sync microphone").start();
    }

    private void startSessionWithPreCapture(
        PreCapture handed,
        double hintOffsetSec,
        long hintClipStartNs,
        String hqVideoUrl,
        String hqTitle,
        String hqArtist
    ) {
        startSessionWithPreCapture(handed, hintOffsetSec, hintClipStartNs, hqVideoUrl, hqTitle, hqArtist,
            null, null, null, null);
    }

    private void startSessionWithPreCapture(
        PreCapture handed, double hintOffsetSec, long hintClipStartNs, String hqVideoUrl, String hqTitle,
        String hqArtist, AudioInput.Stream stream, AudioInput.Decoded streamAudio, Matcher streamMatcher,
        Observation streamSync
    ) {
        Session active = new Session(stream == null ? selected : null, stream == null && downloaded != null);
        if (stream != null) {
            active.stream = stream;
            active.decoded = streamAudio;
            active.preMatcher = streamMatcher;
            active.sync = streamSync;
            active.matching = true;
            active.lastRealMatchNs = streamSync.capturedAtNs;
            active.lastTrailingMatchNs = streamSync.capturedAtNs;
        }
        active.fastMode = fastModeEnabled;
        active.trackLabel = trackLabel;
        active.micSampleRate = handed.micRate;
        active.micAudioSource = handed.micAudioSource;
        active.shazamOffsetSec = hintOffsetSec;
        active.shazamClipStartNs = hintClipStartNs;
        active.hqVideoUrl = hqVideoUrl == null ? "" : hqVideoUrl;
        active.hqTrackTitle = hqTitle == null ? "" : hqTitle;
        active.hqTrackArtist = hqArtist == null ? "" : hqArtist;
        active.preCapture = handed;
        Session previous = session;
        if (previous != null) {
            active.shortTrack = previous.shortTrack;
            active.cleanMode = previous.cleanMode;
            active.trackIsExplicit = previous.trackIsExplicit;
            if (stream == null) {
                active.preDecoded = previous.preDecoded;
                active.preMatcher = previous.preMatcher;
                previous.preDecoded = null;
                previous.preMatcher = null;
            }
            active.discoveredTrack = previous.discoveredTrack;
            active.lockedRecordingKey = previous.lockedRecordingKey;
            active.preVerifiedIntroShiftMs = previous.preVerifiedIntroShiftMs;
            active.hasPreVerifiedIntroShift = previous.hasPreVerifiedIntroShift;
            active.syncTracker.lastIdConfidence = previous.syncTracker.lastIdConfidence;
            active.syncTracker.lastRecognitionOutcome = previous.syncTracker.lastRecognitionOutcome;
            active.syncTracker.lastLookupDurationMs = previous.syncTracker.lastLookupDurationMs;
            active.syncTracker.retryCount = previous.syncTracker.retryCount;
            active.syncTracker.versionKind = previous.syncTracker.versionKind;
            active.syncTracker.versionStatus = previous.syncTracker.versionStatus;
            if (active.discoveredTrack != null) {
                active.trackLabel = active.discoveredTrack.displayName();
                if (active.lockedRecordingKey.isEmpty() && active.discoveredTrack.key != null) {
                    active.lockedRecordingKey = active.discoveredTrack.key;
                }
            }
            String confirmKey = effectiveLockKey(active);
            if (!confirmKey.isEmpty()) {
                active.identityTracker.confirm(confirmKey, System.currentTimeMillis());
            }
        }
        synchronized (handed.handoffLock) {
            session = active;
            handed.owner.set(active);
        }
        if (previous != null) previous.captureActive = false;
        configureSessionUi(active);
        new Thread(() -> capture(active, handed), "song-sync microphone").start();
        if (streamSync != null) applySync(active, streamSync);
    }

    private void startHqUpgrade(Session active) {
        if (active == null || !active.downloadedAudio || active.hqUpgradeStarted || !hqModeEnabled
            || fastModeEnabled || active.fastMode) {
            return;
        }
        String video = active.hqVideoUrl;
        if (video == null || video.isEmpty()) return;
        active.hqUpgradeStarted = true;
        Thread hqThread = new Thread(() -> {
            File hqFile = null;
            try {
                hqFile = File.createTempFile("song-sync-hq-", ".audio", getCacheDir());
                boolean ok = EmbeddedDownloader.fetchHQ(
                    this, video, active.hqTrackTitle, active.hqTrackArtist,
                    hqFile, () -> session == active && active.captureActive,
                    active.cleanMode, active.trackIsExplicit);
                if (!ok || session != active || !active.captureActive) return;
                AudioInput.Decoded hqDecoded = AudioInput.decodeAudio(
                    this, Uri.fromFile(hqFile), () -> session == active && active.captureActive);
                hqFile.delete();
                hqFile = null;
                AudioInput.Decoded fastDecoded = active.decoded;
                PcmPlayer player = pcmPlayer;
                if (session != active || !active.captureActive || fastDecoded == null || player == null) {
                    return;
                }
                int[] lagSamples = new int[1];
                double hqCorr = SpeakerSync.measureAlignment(
                    fastDecoded.matching, hqDecoded.matching, lagSamples);
                if (hqCorr < 0.35) {
                    devLog("hq_rejected",
                        String.format(Locale.ROOT, "corr=%.3f", hqCorr),
                        active, System.nanoTime(), null, hqCorr, 0L);
                    return;
                }
                int shiftSamples6k = lagSamples[0];
                int fastRate = fastDecoded.sampleRate;
                int hqRate = hqDecoded.sampleRate;
                update(active, () -> {
                    if (pcmPlayer != player || !active.captureActive) return;
                    player.upgradeAudio(hqDecoded, shiftSamples6k);
                    active.hqUpgraded = true;
                    File cachedFile = cachedDownloadedFile;
                    if (cachedFile != null && active.file.equals(Uri.fromFile(cachedFile))) {
                        cachedHqDecoded = hqDecoded;
                        cachedHqShiftSamples6k = shiftSamples6k;
                        cachedHqUpgraded = true;
                    }
                    devLog("hq_upgraded",
                        String.format(Locale.ROOT, "%dHz->%dHz shift6k=%d corr=%.3f",
                            fastRate, hqRate, shiftSamples6k, hqCorr),
                        active, System.nanoTime(), null, hqCorr, 0L);
                });
            } catch (IOException | RuntimeException ignored) {
                // Keep playing the initial stream smoothly if HQ upgrade fails.
            } finally {
                if (hqFile != null) hqFile.delete();
            }
        }, "song-sync hq upgrade");
        hqThread.setDaemon(true);
        hqThread.start();
    }

    private void configureSessionUi(Session active) {
        requestNotificationPermissionIfNeeded();
        exportLog.setEnabled(false);
        choose.setEnabled(false);
        online.setEnabled(false);
        online.setText("Identify & sync");
        calibrateSpeaker.setEnabled(false);
        openVideo.setEnabled(true);
        listen.setEnabled(true);
        listen.setAction("Stop sync", Action.STOP);
        progress.setProgress(0);
        resetDisplayedTime();
        String readyMsg = active.stream != null ? "Stream buffered · matching the microphone…" : active.downloadedAudio
            ? "Audio downloaded · matching the microphone…" : "Preparing the recording…";
        status.setText(readyMsg);
        PlaybackKeepAliveService.startOrUpdate(this, active.trackLabel, readyMsg);
        if (mobile.currentTab() == Tab.IDENTIFY || mobile.currentTab() == Tab.LIBRARY) {
            mobile.show(Tab.PLAYER);
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
    }

    private static String calibrationKey(String routedLabel, int outputRate, boolean lowLatency) {
        return "speaker_cal_v1:" + routedLabel + ":" + outputRate + ":" + lowLatency;
    }

    private Integer loadSpeakerCalibrationMs(String routedLabel, int outputRate, boolean lowLatency) {
        String key = calibrationKey(routedLabel, outputRate, lowLatency);
        SharedPreferences sp = prefs();
        if (sp.contains(key)) {
            return Integer.valueOf(sp.getInt(key, 0));
        }
        String fallbackKey = "speaker_cal_v1:" + routedLabel;
        return sp.contains(fallbackKey) ? Integer.valueOf(sp.getInt(fallbackKey, 0)) : null;
    }

    private void saveSpeakerCalibrationMs(
        String routedLabel, int outputRate, boolean lowLatency, int offsetMs
    ) {
        String key = calibrationKey(routedLabel, outputRate, lowLatency);
        prefs().edit()
            .putInt(key, offsetMs)
            .putInt("speaker_cal_v1:" + routedLabel, offsetMs)
            .putBoolean("speaker_cal_last_valid", true)
            .putInt("speaker_cal_last_ms", offsetMs)
            .apply();
    }

    private Integer lastSavedCalibrationMs() {
        SharedPreferences sp = prefs();
        return sp.getBoolean("speaker_cal_last_valid", false)
            ? Integer.valueOf(sp.getInt("speaker_cal_last_ms", 0))
            : null;
    }

    private void clearSpeakerCalibration() {
        SharedPreferences sp = prefs();
        SharedPreferences.Editor editor = sp.edit();
        for (String key : sp.getAll().keySet()) {
            if (key.startsWith("speaker_cal_")) {
                editor.remove(key);
            }
        }
        editor.apply();
        refreshCalibrateButton();
    }

    private void refreshCalibrateButton() {
        if (calibrateSpeaker == null) return;
        if (calibrating) {
            calibrateSpeaker.setText("Cancel calibration");
            return;
        }
        Integer saved = lastSavedCalibrationMs();
        calibrateSpeaker.setText(saved == null
            ? "Calibrate speaker"
            : String.format(Locale.ROOT, "Calibrate speaker · %+d ms", saved));
    }

    private void onCalibrateSpeaker() {
        if (calibrating) {
            finishSession("Speaker calibration cancelled.");
            return;
        }
        if (session != null) return;
        Integer saved = lastSavedCalibrationMs();
        if (saved == null) {
            beginCalibrationWithPermission();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("Built-in speaker calibration")
            .setMessage(String.format(Locale.ROOT,
                "Saved speaker offset is %+d ms. Re-run in a quiet room if timing feels off.", saved))
            .setPositiveButton("Calibrate again", (d, w) -> beginCalibrationWithPermission())
            .setNeutralButton("Reset to 0 ms", (d, w) -> {
                clearSpeakerCalibration();
                status.setText("Speaker calibration cleared.");
                showCalibrationStatus(status.getText());
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private int nativeOutputSampleRate(int fallbackRate) {
        AudioManager audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audioManager != null) {
            String rateProp = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
            if (rateProp != null) {
                try {
                    int parsed = Integer.parseInt(rateProp);
                    if (parsed >= 16000 && parsed <= 192000) return parsed;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return fallbackRate > 0 ? fallbackRate : 48000;
    }

    private static AudioTrack openPlaybackTrack(int outputRate, int channels) {
        int channelMask = channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBufferBytes = AudioTrack.getMinBufferSize(
            outputRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferBytes <= 0) throw new IllegalStateException("Invalid audio output buffer size.");
        int blockFrames = Math.max(1, outputRate / 100);
        int targetBytes = Math.max(minBufferBytes, blockFrames * 6 * channels * Short.BYTES);
        int[] modes = {AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, AudioTrack.PERFORMANCE_MODE_NONE};
        for (int mode : modes) {
            AudioTrack candidate = null;
            try {
                AudioTrack.Builder builder = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(outputRate)
                        .setChannelMask(channelMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(targetBytes);
                if (Build.VERSION.SDK_INT >= 26) {
                    builder.setPerformanceMode(mode);
                }
                candidate = builder.build();
                if (candidate.getState() == AudioTrack.STATE_INITIALIZED) {
                    return candidate;
                }
                candidate.release();
            } catch (RuntimeException error) {
                if (candidate != null) {
                    try {
                        candidate.release();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        throw new IllegalStateException("AudioTrack failed to initialize.");
    }

    private void startSpeakerCalibration() {
        if (session != null) return;
        audioImportGeneration++;
        Session active = new Session(null);
        calibrating = true;
        session = active;
        exportLog.setEnabled(false);
        choose.setEnabled(false);
        listen.setEnabled(false);
        online.setEnabled(false);
        openVideo.setEnabled(false);
        refreshCalibrateButton();
        status.setText("Calibrating speaker… keep the phone still and quiet.");

        new Thread(() -> {
            AudioRecord mic = null;
            AudioTrack track = null;
            Thread calMicThread = null;
            final Object calLock = new Object();
            final boolean[] micStop = {false};
            final float[] micBuf = new float[4 * Matcher.RATE];
            final int[] micCount = {0};
            final ArrayList<Long> tsStarts = new ArrayList<>();
            final ArrayList<Long> fallbackStarts = new ArrayList<>();
            final AtomicReference<IOException> micErr = new AtomicReference<>();

            try {
                mic = openSyncMic(active);
                final AudioRecord openedMic = mic;
                final int micRate = active.micSampleRate > 0 ? active.micSampleRate : MIC_RATE;
                calMicThread = new Thread(() -> {
                    short[] buf = new short[Math.max(512, micRate / 30)];
                    AudioTimestamp ts = new AudioTimestamp();
                    long frames = 0;
                    try {
                        AudioInput.Downsampler ds = new AudioInput.Downsampler(micRate);
                        AudioInput.Sink sink = s -> {
                            int idx = micCount[0];
                            if (idx < micBuf.length) {
                                micBuf[idx] = s;
                                micCount[0] = idx + 1;
                            }
                        };
                        while (session == active && active.captureActive) {
                            synchronized (calLock) {
                                if (micStop[0]) break;
                            }
                            int count = openedMic.read(buf, 0, buf.length);
                            if (count <= 0) throw new IOException("Microphone recording stopped.");
                            frames += count;
                            long now = System.nanoTime();
                            long end = now;
                            boolean timestamped = false;
                            if (openedMic.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC)
                                == AudioRecord.SUCCESS && ts.nanoTime > 0 && ts.framePosition > 0) {
                                long predicted = PlaybackTiming.captureEnd(
                                    ts.nanoTime, ts.framePosition, frames, micRate);
                                long sanitized = PlaybackTiming.sanitizeMicCaptureEndNs(predicted, now);
                                if (sanitized >= 0) {
                                    end = sanitized;
                                    timestamped = true;
                                }
                            }
                            synchronized (calLock) {
                                for (int i = 0; i < count; i++) {
                                    ds.feed(buf[i] / 32768f, sink);
                                }
                                int n = micCount[0];
                                if (n > 0 && n < micBuf.length) {
                                    long estStart = end - Math.round(n * 1_000_000_000.0 / Matcher.RATE);
                                    if (timestamped) {
                                        tsStarts.add(estStart);
                                    } else {
                                        fallbackStarts.add(estStart);
                                    }
                                }
                            }
                        }
                    } catch (IOException error) {
                        micErr.compareAndSet(null, error);
                    }
                }, "song-sync cal mic");
                calMicThread.start();

                int outputRate = nativeOutputSampleRate(48000);
                int channels = 2;
                track = openPlaybackTrack(outputRate, channels);
                boolean lowLatency = Build.VERSION.SDK_INT >= 26
                    && track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
                int bufferFrames = track.getBufferSizeInFrames();
                int blockFrames = Math.max(1, outputRate / 100);
                float[] pattern = SpeakerSync.ChirpPattern.generate(outputRate);
                int leadFrames = (int) Math.round(0.45 * outputRate);
                int gapFrames = (int) Math.round(0.55 * outputRate);
                int tailFrames = (int) Math.round(0.60 * outputRate);
                int burst1Start = leadFrames;
                int burst2Start = leadFrames + pattern.length + gapFrames;
                int totalFrames = burst2Start + pattern.length + tailFrames;

                PlaybackTiming.OutputClockSmoother smoother = new PlaybackTiming.OutputClockSmoother();
                AudioTimestamp outTs = new AudioTimestamp();
                short[] pcm = new short[blockFrames * channels];
                long writtenFrames = 0;
                long burst1PresentationNs = 0L;
                long burst2PresentationNs = 0L;
                String detectedRoute = "";

                track.play();
                while (writtenFrames < totalFrames && session == active && active.captureActive) {
                    AudioDeviceInfo routed = track.getRoutedDevice();
                    if (routed != null) {
                        detectedRoute = routedDeviceLabel(routed);
                        if (!detectedRoute.isEmpty() && !"built_in_speaker".equals(detectedRoute)) {
                            update(active, () -> finishSession(
                                "Disconnect headphones or Bluetooth before calibrating the built-in speaker."));
                            return;
                        }
                    }

                    int chunkFrames = (int) Math.min(blockFrames, totalFrames - writtenFrames);
                    long now = System.nanoTime();
                    long queuedFrames = Math.max(0L, Math.min(bufferFrames,
                        writtenFrames - (track.getPlaybackHeadPosition() & 0xFFFFFFFFL)));
                    long presentationNs = now + queuedFrames * 1_000_000_000L / outputRate + 40_000_000L;
                    boolean hasTs = track.getTimestamp(outTs);
                    long smoothed = smoother.update(
                        now, hasTs, outTs.nanoTime, outTs.framePosition,
                        writtenFrames, outputRate, track.getUnderrunCount());
                    if (smoothed >= 0) {
                        presentationNs = smoothed;
                    }

                    if (writtenFrames <= burst1Start && burst1Start < writtenFrames + chunkFrames) {
                        burst1PresentationNs = presentationNs
                            + Math.round((burst1Start - writtenFrames) * 1_000_000_000.0 / outputRate);
                    }
                    if (writtenFrames <= burst2Start && burst2Start < writtenFrames + chunkFrames) {
                        burst2PresentationNs = presentationNs
                            + Math.round((burst2Start - writtenFrames) * 1_000_000_000.0 / outputRate);
                    }

                    for (int f = 0; f < chunkFrames; f++) {
                        long pos = writtenFrames + f;
                        float sample = 0f;
                        if (pos >= burst1Start && pos < burst1Start + pattern.length) {
                            sample = pattern[(int) (pos - burst1Start)];
                        } else if (pos >= burst2Start && pos < burst2Start + pattern.length) {
                            sample = pattern[(int) (pos - burst2Start)];
                        }
                        short s = (short) Math.max(-32768, Math.min(32767, Math.round(sample * 32767.0f)));
                        pcm[f * 2] = s;
                        pcm[f * 2 + 1] = s;
                    }

                    int offset = 0;
                    int needed = chunkFrames * channels;
                    while (offset < needed && session == active && active.captureActive) {
                        int wrote = track.write(pcm, offset, needed - offset);
                        if (wrote < 0) throw new IOException("AudioTrack write failed.");
                        if (wrote == 0) break;
                        offset += wrote;
                        writtenFrames += wrote / channels;
                    }
                }

                if (session != active || !active.captureActive) return;
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (session != active || !active.captureActive) return;

                synchronized (calLock) {
                    micStop[0] = true;
                }
                calMicThread.join(500);
                closeMic(mic);
                mic = null;
                calMicThread = null;

                IOException captureException = micErr.get();
                if (captureException != null) throw captureException;

                final float[] recorded;
                final long micStartNs;
                synchronized (calLock) {
                    recorded = Arrays.copyOf(micBuf, micCount[0]);
                    ArrayList<Long> starts = tsStarts.isEmpty() ? fallbackStarts : tsStarts;
                    if (starts.isEmpty()) {
                        micStartNs = 0L;
                    } else {
                        Collections.sort(starts);
                        micStartNs = starts.get(starts.size() / 2);
                    }
                }

                if (micStartNs == 0L || burst1PresentationNs == 0L || burst2PresentationNs == 0L) {
                    update(active, () -> finishSession(
                        "Calibration signal was unclear. Raise media volume slightly and try again."));
                    return;
                }

                float[] dsPatternBuf = new float[pattern.length];
                int[] dsPatCount = {0};
                AudioInput.Downsampler patDs = new AudioInput.Downsampler(outputRate);
                AudioInput.Sink patSink = s -> dsPatternBuf[dsPatCount[0]++] = s;
                for (float v : pattern) patDs.feed(v, patSink);
                float[] dsPattern = Arrays.copyOf(dsPatternBuf, dsPatCount[0]);

                SpeakerSync.ChirpPattern.CalibrationHit h1 =
                    SpeakerSync.ChirpPattern.measureBurstDelayMs(
                        recorded, dsPattern, micStartNs, burst1PresentationNs);
                SpeakerSync.ChirpPattern.CalibrationHit h2 =
                    SpeakerSync.ChirpPattern.measureBurstDelayMs(
                        recorded, dsPattern, micStartNs, burst2PresentationNs);
                Integer resultMs = SpeakerSync.ChirpPattern.combineTwoBursts(h1, h2);
                final String finalRoute = detectedRoute.isEmpty() ? "built_in_speaker" : detectedRoute;
                if (resultMs != null) {
                    int calibratedMs = resultMs.intValue();
                    saveSpeakerCalibrationMs(finalRoute, outputRate, lowLatency, calibratedMs);
                    update(active, () -> finishSession(
                        String.format(Locale.ROOT, "Speaker calibrated (%+d ms).", calibratedMs)));
                } else {
                    update(active, () -> finishSession(
                        "Calibration signal was unclear. Raise media volume slightly and try again."));
                }
            } catch (IOException | RuntimeException error) {
                devLog("calibration_error", error.getMessage(), active, System.nanoTime(), null, null, 0L);
                update(active, () -> finishSession(friendlyErrorMessage(
                    "Speaker calibration couldn’t finish. Try again in a quiet room.", error)));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                synchronized (calLock) {
                    micStop[0] = true;
                }
                if (calMicThread != null) {
                    try {
                        calMicThread.join(400);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (mic != null) closeMic(mic);
                if (track != null) {
                    try {
                        if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) track.stop();
                    } catch (IllegalStateException ignored) {
                    } finally {
                        track.release();
                    }
                }
            }
        }, "song-sync speaker calibration").start();
    }

    private void capture(Session active, PreCapture handed) {
        AudioRecord mic = null;
        Thread prepareThread = null;
        Thread matcherThread = null;
        try {
            if (session != active || !active.captureActive) return;
            AtomicReference<Matcher> preparedMatcher = new AtomicReference<>();
            AtomicReference<Throwable> prepareError = new AtomicReference<>();
            CountDownLatch prepared = new CountDownLatch(1);
            prepareThread = new Thread(() -> {
                try {
                    AudioInput.Decoded decoded = null;
                    Matcher built = null;
                    File cachedFile = cachedDownloadedFile;
                    AudioInput.Decoded reusableAudio = cachedDecoded;
                    Matcher reusableMatcher = cachedMatcher;
                    if (active.stream != null) {
                        decoded = active.decoded;
                        built = active.preMatcher;
                        active.preMatcher = null;
                    } else if (active.preDecoded != null && active.preMatcher != null) {
                        decoded = active.preDecoded;
                        built = active.preMatcher;
                        active.preDecoded = null;
                        active.preMatcher = null;
                    } else if (cachedFile != null && active.file != null
                        && active.file.equals(Uri.fromFile(cachedFile))
                        && reusableAudio != null && reusableMatcher != null) {
                        decoded = reusableAudio;
                        built = reusableMatcher;
                    } else {
                        decoded = AudioInput.decodeAudio(this, active.file, () -> session == active);
                        if (session != active || !active.captureActive) return;
                        if (decoded.matching.length < MIN_RECORDING_SAMPLES) {
                            throw new IOException("Choose a recording that is at least 6 seconds long.");
                        }
                        if (active.downloadedAudio && AudioInput.detectAnomalousRepeat(decoded.matching)) {
                            update(active, this::clearDownload);
                            throw new IOException("Downloaded stream contained duplicated audio segments.");
                        }
                        built = new Matcher(decoded.matching);
                        if (cachedFile != null && active.file != null
                            && active.file.equals(Uri.fromFile(cachedFile))) {
                            AudioInput.Decoded preparedAudio = decoded;
                            Matcher preparedIndex = built;
                            update(active, () -> {
                                if (cachedFile.equals(cachedDownloadedFile)) {
                                    cachedDecoded = preparedAudio;
                                    cachedMatcher = preparedIndex;
                                }
                            });
                        }
                    }
                    active.decoded = decoded;
                    if (PlaybackTiming.isShortTrack(decoded.durationMs())) {
                        active.shortTrack = true;
                    }
                    preparedMatcher.set(built);
                    active.readyAtNs = System.nanoTime();
                    if (active.stream != null) return;
                    built.warmupLandmarksAsync();
                    OnlineService.Track track = active.discoveredTrack != null ? active.discoveredTrack : foundTrack;
                    int effectiveDurMs = decoded.durationMs();
                    if (active.hasPreVerifiedIntroShift && Math.abs(active.preVerifiedIntroShiftMs) >= 1500) {
                        effectiveDurMs = Math.max(0, effectiveDurMs + active.preVerifiedIntroShiftMs);
                    } else if (!active.hasPreVerifiedIntroShift && cachedHasIntroShift
                        && (cachedDownloadedTrack == null || track == null || cachedDownloadedTrack.sameSong(track))
                        && Math.abs(cachedIntroShiftMs) >= 1500) {
                        active.hasPreVerifiedIntroShift = true;
                        active.preVerifiedIntroShiftMs = cachedIntroShiftMs;
                        effectiveDurMs = Math.max(0, effectiveDurMs + cachedIntroShiftMs);
                    }
                    int durSec = Math.max(0, (int) Math.round(effectiveDurMs / 1000.0));
                    LyricsService.Lyrics existingLyrics = activeLyrics;
                    boolean needsExactDurationRefetch = existingLyrics == null
                        || (!existingLyrics.instrumental && durSec > 0
                            && (existingLyrics.durationSec <= 0
                                || Math.abs(existingLyrics.durationSec - durSec) > 4));
                    if (track != null && isSameLockedRecording(active, track)
                        && needsExactDurationRefetch && !"loading".equals(lyricsStatusText)) {
                        update(active, () -> fetchLyricsAsync(
                            "track:" + track.key + ":" + track.title + ":studio" + durSec,
                            track.title, track.artist, track.album, durSec, track.fallbackLyrics));
                    } else {
                        String curKey = lyricsRequestKey;
                        if (curKey != null && !curKey.isEmpty() && rawFetchedLyrics != null
                            && (existingLyrics == null || !existingLyrics.acousticallyAligned)) {
                            alignCurrentLyricsAsync(active, curKey);
                        } else if (active.vocalFeatures == null) {
                            Thread featWarm = new Thread(() -> ensureVocalFeatures(active), "song-sync vocal feat");
                            featWarm.setDaemon(true);
                            featWarm.start();
                        }
                    }
                } catch (Throwable error) {
                    prepareError.set(error);
                } finally {
                    prepared.countDown();
                }
            }, "song-sync prepare");
            prepareThread.start();

            boolean useHanded = false;
            if (handed != null) {
                synchronized (handed.handoffLock) {
                    useHanded = handed.active && handed.thread != null && handed.thread.isAlive()
                        && handed.micError == null;
                }
                if (!useHanded) {
                    handed.stop();
                    if (handed.thread != null) {
                        try {
                            handed.thread.join(500);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    handed = null;
                }
            }
            if (!useHanded) {
                if (session != active || !active.captureActive) return;
                mic = openSyncMic(active);
                active.activeMic = mic;
            }
            if (session != active || !active.captureActive) return;
            update(active, () -> {
                if (!started) status.setText(active.stream != null
                    ? "Stream buffered · matching the microphone…" : active.downloadedAudio
                    ? "Audio downloaded · matching the microphone…" : "Listening… Keep the source playing.");
            });
            Window window = useHanded ? handed.window : new Window();
            matcherThread = new Thread(() -> {
                try {
                    prepared.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
                Throwable err = prepareError.get();
                if (err != null) {
                    devLog("prepare_error", err.getMessage(), active, System.nanoTime(), null, null, 0L);
                    update(active, () -> finishSession(
                        friendlyErrorMessage("Couldn’t open this recording.", err)));
                    return;
                }
                Matcher matcher = preparedMatcher.get();
                AudioInput.Decoded decoded = active.decoded;
                if (matcher == null || decoded == null || session != active || !active.captureActive) return;
                int maxQuery = (active.shortTrack || PlaybackTiming.isShortTrack(decoded.durationMs()))
                    ? SHORT_QUERY_SAMPLES : QUERY_SAMPLES;
                int querySamples = Math.min(maxQuery, decoded.matching.length);
                matchLoop(active, matcher, window, querySamples);
            }, "song-sync matcher");
            matcherThread.start();
            if (useHanded && handed.thread != null) {
                try {
                    handed.thread.join();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                if (session == active && active.captureActive) {
                    IOException err = handed.micError;
                    devLog("capture_error", err != null ? err.getMessage() : "handed_mic_stopped",
                        active, System.nanoTime(), null, null, 0L);
                    update(active, () -> finishSession(
                        friendlyErrorMessage("Microphone recording stopped.", err)));
                }
            } else {
                captureLoop(active, mic, window);
            }
        } catch (IOException | RuntimeException error) {
            devLog("capture_error", error.getMessage(), active, System.nanoTime(), null, null, 0L);
            update(active, () -> finishSession(
                friendlyErrorMessage("Couldn’t open this recording.", error)));
        } finally {
            active.captureActive = false;
            if (handed != null) {
                handed.stop();
                if (handed.thread != null) {
                    try {
                        handed.thread.join(500);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            closeMic(mic);
            active.activeMic = null;
            if (prepareThread != null) prepareThread.interrupt();
            if (matcherThread != null) {
                matcherThread.interrupt();
                try {
                    matcherThread.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private AudioRecord openSyncMic(Session active) throws IOException {
        AudioManager audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        int nativeRate = 48000;
        boolean unprocessedSupported = false;
        if (audioManager != null) {
            String rateProp = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
            if (rateProp != null) {
                try {
                    int parsed = Integer.parseInt(rateProp);
                    if (parsed >= 16000 && parsed <= 96000) nativeRate = parsed;
                } catch (NumberFormatException ignored) {
                }
            }
            unprocessedSupported = "true".equals(
                audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        }

        int[] rates = new int[]{nativeRate, 48000, 44100, MIC_RATE};
        int[] sources = unprocessedSupported
            ? new int[]{MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC}
            : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};

        for (int source : sources) {
            for (int rate : rates) {
                int minBuffer = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (minBuffer <= 0) continue;
                int bufferBytes = Math.max(minBuffer, (rate * 2) * Short.BYTES);
                AudioRecord candidate = null;
                try {
                    candidate = new AudioRecord(
                        source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
                    if (candidate.getState() != AudioRecord.STATE_INITIALIZED) {
                        closeMic(candidate);
                        continue;
                    }
                    candidate.startRecording();
                    if (candidate.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        closeMic(candidate);
                        continue;
                    }
                    active.micSampleRate = rate;
                    active.micAudioSource = sourceName(source);
                    return candidate;
                } catch (RuntimeException error) {
                    if (candidate != null) closeMic(candidate);
                }
            }
        }
        throw new IOException("Couldn’t open the microphone.");
    }

    private static String sourceName(int source) {
        if (source == MediaRecorder.AudioSource.UNPROCESSED) return "unprocessed";
        if (source == MediaRecorder.AudioSource.VOICE_RECOGNITION) return "voice_recognition";
        if (source == MediaRecorder.AudioSource.MIC) return "mic";
        return String.valueOf(source);
    }

    private static void stopMic(AudioRecord mic) {
        if (mic == null) return;
        synchronized (mic) {
            try {
                if (mic.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) mic.stop();
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private static void closeMic(AudioRecord mic) {
        if (mic == null) return;
        synchronized (mic) {
            stopMic(mic);
            try {
                mic.release();
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private void captureLoop(Session active, AudioRecord mic, Window window) throws IOException {
        int micRate = active.micSampleRate > 0 ? active.micSampleRate : MIC_RATE;
        AudioInput.Downsampler downsampler = new AudioInput.Downsampler(micRate);
        AudioTimestamp timestamp = new AudioTimestamp();
        short[] buffer = new short[Math.max(512, micRate / 30)];
        long frames = 0;
        try {
            while (session == active && active.captureActive) {
                int count = mic.read(buffer, 0, buffer.length);
                if (count <= 0) {
                    if (session != active || !active.captureActive) break;
                    if (count == 0) continue;
                    throw new IOException("Microphone recording stopped (AudioRecord " + count + ").");
                }
                frames += count;
                long now = System.nanoTime();
                long end = now;
                boolean timestamped = false;
                if (mic.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                    && timestamp.nanoTime > 0 && timestamp.framePosition > 0) {
                    long predicted = PlaybackTiming.captureEnd(
                        timestamp.nanoTime, timestamp.framePosition, frames, micRate);
                    active.micTimestampRawOffsetMs = (predicted - now) / 1_000_000L;
                    long sanitized = PlaybackTiming.sanitizeMicCaptureEndNs(predicted, now);
                    if (sanitized >= 0) {
                        end = sanitized;
                        timestamped = true;
                        active.micTimestampDelayMs = Math.max(0L, (now - end) / 1_000_000L);
                    }
                }
                synchronized (window) {
                    for (int i = 0; i < count; i++) downsampler.feed(buffer[i] / 32768f, window);
                    window.feed16k(buffer, count, micRate, end);
                    window.markBatch(end, timestamped);
                }
                int vizLen = active.micVizSamples.length;
                if (count > 0) {
                    synchronized (active.micVizSamples) {
                        for (int i = 0; i < vizLen; i++) {
                            int idx = Math.min(count - 1, (i * count) / vizLen);
                            active.micVizSamples[i] = buffer[idx] / 32768f;
                        }
                        active.micVizAtNs = now;
                    }
                }
            }
        } finally {
            active.captureActive = false;
            window.wake();
        }
    }

    private void matchLoop(Session active, Matcher matcher, Window window, int querySamples) {
        long lastCheck = 0;
        long lastIdentityCheckAtMs = 0L;
        boolean wasPaused = false;
        AudioInput.Decoded decoded = active.decoded;
        int durationMs = decoded != null ? decoded.durationMs() : 0;
        while (session == active && active.captureActive) {
            if (active.stream != null) {
                AudioInput.Decoded latest = active.stream.audio;
                Observation playing = active.sync;
                if (latest != null && latest != decoded && (playing == null
                    || decoded.bufferedEndMs() - playing.millisecondsAt(System.nanoTime()) < 7000.0)) {
                    matcher = new Matcher(latest.matching);
                    active.decoded = decoded = latest;
                    active.chromaIndex = null;
                }
            }
            if (active.paused) {
                wasPaused = true;
                active.pending = null;
                window.waitForUpdate(200);
                continue;
            }
            if (wasPaused) {
                lastCheck = 0;
                wasPaused = false;
            }
            boolean fast = fastModeEnabled || active.fastMode;
            boolean shortTrack = active.shortTrack || PlaybackTiming.isShortTrack(durationMs);
            boolean fastSync = fast || shortTrack;
            long now = System.nanoTime();
            long interval;
            if (active.sync == null) {
                interval = shortTrack ? 100_000_000L : (fast ? 150_000_000L : 200_000_000L);
            } else if (started) {
                boolean recovering = active.pending != null
                    || active.syncTracker.state != PlaybackTiming.SyncState.SYNCED;
                if (shortTrack && fast) {
                    interval = recovering
                        ? PlaybackTiming.SHORT_MODE_RECOVERY_INTERVAL_NS
                        : PlaybackTiming.SHORT_MODE_CHECK_INTERVAL_NS;
                } else {
                    interval = fast
                        ? (recovering ? PlaybackTiming.FAST_MODE_RECOVERY_INTERVAL_NS : PlaybackTiming.FAST_MODE_CHECK_INTERVAL_NS)
                        : (recovering ? PlaybackTiming.RECOVERY_CHECK_INTERVAL_NS : PlaybackTiming.FAST_CHECK_INTERVAL_NS);
                }
            } else {
                interval = active.syncTracker.nextCheckIntervalNs(false, fastSync);
            }
            if (lastCheck != 0 && now - lastCheck < interval) {
                long waitMs = Math.max(10L, (interval - (now - lastCheck)) / 1_000_000L);
                window.waitForUpdate(Math.min(200L, waitMs));
                continue;
            }
            Snapshot snap = active.sync == null
                ? window.snapshotInitial(Math.min(EARLY_QUERY_SAMPLES, querySamples), querySamples, TRACKING_SAMPLES)
                : window.snapshot(querySamples, TRACKING_SAMPLES);
            if (snap == null) {
                window.waitForUpdate(100);
                continue;
            }
            now = System.nanoTime();
            if (now - snap.endNs > PlaybackTiming.MAX_CAPTURE_AGE_NS) {
                window.waitForUpdate(50);
                continue;
            }

            Observation last = active.sync;
            Observation pending = active.pending;
            long end = snap.endNs;
            active.lastCaptureAgeMs = Math.max(0, (now - end) / 1_000_000L);
            double sumSq = 0;
            for (float s : snap.query) sumSq += (double) s * s;
            double rms = Math.sqrt(sumSq / snap.query.length);
            active.lastMicDbfs = 20.0 * Math.log10(Math.max(rms, 1e-9));
            if (last == null && !Double.isFinite(active.initialPreLockDbfs)) {
                active.initialPreLockDbfs = active.lastMicDbfs;
            }
            Matcher.SignalQuality sigQuality = Matcher.evaluateSignal(snap.query, Matcher.RATE);
            double prevFloor = active.noiseFloorRms;
            if (rms < prevFloor) {
                double nextFloor = prevFloor + 0.25 * (rms - prevFloor);
                active.noiseFloorRms = Math.max(2e-5, Math.min(0.02, nextFloor));
            } else if ((sigQuality.isSilence || !sigQuality.usable) && rms < Math.max(8e-5, prevFloor * 1.4)) {
                double nextFloor = prevFloor + 0.04 * (rms - prevFloor);
                active.noiseFloorRms = Math.max(2e-5, Math.min(0.02, nextFloor));
            }
            boolean quiet = sigQuality.isSilence || rms < 4e-5
                || (!sigQuality.usable && rms < active.noiseFloorRms * 1.25);
            boolean weakMusic = !quiet && rms < 0.015 && (rms < 4.0 * active.noiseFloorRms
                || (last == null && !sigQuality.usable && active.lastMicDbfs < -60.0));
            if (quiet) {
                if (active.continuousQuietStartNs == 0L) active.continuousQuietStartNs = end;
                active.weakMusicStartNs = 0L;
                if (last != null && active.quietStartNs == 0L) active.quietStartNs = end;
            } else {
                active.continuousQuietStartNs = 0L;
                if (active.quietStartNs > 0L) {
                    active.quietAccumNs += Math.max(0L, end - active.quietStartNs);
                    active.quietStartNs = 0L;
                }
                if (weakMusic && last == null) {
                    if (active.weakMusicStartNs == 0L) active.weakMusicStartNs = end;
                } else if (!weakMusic) {
                    active.weakMusicStartNs = 0L;
                }
            }
            long trackAt = end - snap.tracking.length * 1_000_000_000L / Matcher.RATE;
            long queryAt = end - snap.query.length * 1_000_000_000L / Matcher.RATE;
            long at = trackAt;
            Matcher.Hit hit = null;

            PcmPlayer activePlayerForCheck = pcmPlayer;
            boolean speakerRelock = active.speakerRelockUntilNs > now;
            boolean isolatedMic = speakerRelock && end - active.speakerRelockStartedNs >= 3_900_000_000L;
            boolean speakerOutput = started && activePlayerForCheck != null
                && SpeakerSync.isBuiltInSpeakerLabel(activePlayerForCheck.routedOutputDevice) && !isolatedMic;
            boolean speakerLatencyKnown = speakerOutput
                && (activePlayerForCheck.hasCalibratedOffset || "confirmed".equals(active.speakerProbeState));
            boolean useFallbackSpeakerAec = speakerOutput
                && !speakerLatencyKnown
                && activePlayerForCheck.startedPlayingAtNs > 0L
                && now - activePlayerForCheck.startedPlayingAtNs >= 400_000_000L;
            boolean canRunSpeakerAec = speakerLatencyKnown || useFallbackSpeakerAec;
            boolean aecActive = false;
            double aecErleDb = 0.0;
            float[] trackInput = snap.tracking;
            float[] queryInput = isolatedMic ? snap.tracking : snap.query;
            if (isolatedMic) queryAt = trackAt;
            boolean queryEchoCancelled = false;
            long aecLagNs = speakerLatencyKnown
                ? activePlayerForCheck.activeSpeakerOffsetMs * 1_000_000L
                : (useFallbackSpeakerAec ? 20_000_000L : 0L);

            if (!quiet && speakerOutput && !activePlayerForCheck.hasCalibratedOffset && last != null) {
                runPassiveEchoProbe(active, activePlayerForCheck, matcher, snap.tracking, last, end, now);
                speakerLatencyKnown = "confirmed".equals(active.speakerProbeState);
                if (speakerLatencyKnown) {
                    canRunSpeakerAec = true;
                    aecLagNs = activePlayerForCheck.activeSpeakerOffsetMs * 1_000_000L;
                }
            }

            if (!quiet && last != null && canRunSpeakerAec) {
                AdaptiveEchoCanceller.Result res = cancelEcho6k(
                    active, snap.tracking, end, aecLagNs);
                if (res.active) {
                    trackInput = res.residual;
                    aecActive = true;
                    aecErleDb = res.erleDb;
                }
            }

            if (!quiet) {
                if (last == null) {
                    final AudioInput.Decoded decodedRef = active.decoded;
                    if (Double.isFinite(active.shazamOffsetSec)
                        && active.shazamOffsetSec >= -15.0
                        && active.shazamClipStartNs > 0L
                        && decodedRef != null
                        && decodedRef.matching != null) {
                        double sourceOffsetSec = active.shazamOffsetSec
                            - (active.hasPreVerifiedIntroShift ? active.preVerifiedIntroShiftMs / 1000.0 : 0.0);
                        if (active.downloadedAudio && snap.query.length >= 4 * Matcher.RATE) {
                            int sectionLength = Math.min(snap.query.length, 6 * Matcher.RATE);
                            float[] section = sectionLength == snap.query.length ? snap.query
                                : Arrays.copyOfRange(snap.query, snap.query.length - sectionLength, snap.query.length);
                            long sectionAt = end - sectionLength * 1_000_000_000L / Matcher.RATE;
                            double expectedSec = sourceOffsetSec
                                + (sectionAt - active.shazamClipStartNs) / 1_000_000_000.0;
                            hit = matcher.trackHintedSections(section,
                                (int) Math.round(expectedSec * Matcher.RATE), 0, "hint");
                            if (hit != null) at = sectionAt;
                        }
                        double expectedTrackSec = sourceOffsetSec
                            + (trackAt - active.shazamClipStartNs) / 1_000_000_000.0;
                        int expectedTrackSample = (int) Math.round(expectedTrackSec * Matcher.RATE);
                        if (hit == null && expectedTrackSample >= 0
                            && expectedTrackSample < decodedRef.matching.length - snap.tracking.length) {
                            Matcher.Hit hintHit = matcher.trackWide(
                                snap.tracking, expectedTrackSample, 2 * Matcher.RATE);
                            if (hintHit != null && hintHit.score >= 0.30) {
                                at = trackAt;
                                hit = hintHit;
                            }
                        }
                        if (hit == null && snap.query.length >= EARLY_QUERY_SAMPLES) {
                            double expectedQuerySec = sourceOffsetSec
                                + (queryAt - active.shazamClipStartNs) / 1_000_000_000.0;
                            int expectedQuerySample = (int) Math.round(expectedQuerySec * Matcher.RATE);
                            if (expectedQuerySample >= -15 * Matcher.RATE
                                && expectedQuerySample < decodedRef.matching.length) {
                                Matcher.Hit nearHit = matcher.trackNear(
                                    snap.query,
                                    Math.max(0, Math.min(decodedRef.matching.length - snap.query.length, expectedQuerySample)),
                                    8 * Matcher.RATE);
                                if (nearHit != null) {
                                    at = queryAt;
                                    hit = nearHit;
                                } else {
                                    // Widen -12s..+36s around Shazam offset to handle video/dialogue intro gaps.
                                    Matcher.Hit rangeHit = matcher.trackRange(
                                        snap.query,
                                        expectedQuerySample - 12 * Matcher.RATE,
                                        expectedQuerySample + 36 * Matcher.RATE,
                                        "hint_range");
                                    if (rangeHit == null) {
                                        // Repeating trap/phonk loops can have multiple peaks inside a 48s window; pick nearest.
                                        rangeHit = matcher.trackNear(
                                            snap.query,
                                            Math.max(0, Math.min(decodedRef.matching.length - snap.query.length, expectedQuerySample)),
                                            22 * Matcher.RATE);
                                    }
                                    if (rangeHit == null) {
                                        // Bounded low-volume fallback when Shazam offset is available.
                                        rangeHit = matcher.trackRange(
                                            snap.query,
                                            expectedQuerySample - 15 * Matcher.RATE,
                                            expectedQuerySample + 65 * Matcher.RATE,
                                            "hint_lowvol",
                                            0.14,
                                            1.22);
                                        if (rangeHit == null) {
                                            rangeHit = matcher.trackNear(
                                                snap.query,
                                                Math.max(0, Math.min(decodedRef.matching.length - snap.query.length, expectedQuerySample)),
                                                28 * Matcher.RATE,
                                                0.14);
                                        }
                                    }
                                    if (rangeHit != null) {
                                        at = queryAt;
                                        hit = rangeHit;
                                    }
                                }
                            }
                        }
                    }
                    if (hit == null && active.chorusCandidates != null && active.chorusCapturedAtNs > 0L) {
                        int deltaSamples = (int) Math.round(
                            (queryAt - active.chorusCapturedAtNs) * Matcher.RATE / 1_000_000_000.0);
                        if (deltaSamples > 0 && deltaSamples <= 15 * Matcher.RATE) {
                            Matcher.Hit resolvedChorus = matcher.disambiguateCandidates(
                                snap.query, active.chorusCandidates, deltaSamples, (250 * Matcher.RATE) / 1000);
                            if (resolvedChorus != null) {
                                at = queryAt;
                                hit = resolvedChorus;
                                active.chorusCandidates = null;
                            }
                        } else if (deltaSamples > 15 * Matcher.RATE) {
                            active.chorusCandidates = null;
                        }
                    }
                    if (hit == null) {
                        at = queryAt;
                        boolean shazamHintFresh = Double.isFinite(active.shazamOffsetSec)
                            && active.shazamOffsetSec >= -15.0
                            && active.shazamClipStartNs > 0L
                            && Math.abs(queryAt - active.shazamClipStartNs) <= 35_000_000_000L;
                        if (snap.query.length < querySamples) {
                            Matcher.Hit earlyHit = matcher.locateLandmarksOnly(snap.query);
                            if (earlyHit != null && earlyHit.score >= 0.30) {
                                hit = earlyHit;
                            }
                        } else {
                            hit = matcher.locate(snap.query);
                            if (hit != null && hit.score < 0.28
                                && ("landmarks".equals(hit.method) || "fft_lowvol".equals(hit.method))
                                && active.chorusCandidates == null) {
                                Matcher.Hit[] ambigCands = matcher.locateCandidates(snap.query, 5, false);
                                if (ambigCands.length >= 2 || (active.initialMisses < 2 && hit.score < 0.26)) {
                                    active.chorusCandidates = ambigCands.length >= 2
                                        ? ambigCands : new Matcher.Hit[]{hit};
                                    active.chorusCapturedAtNs = queryAt;
                                    active.syncTracker.transition(
                                        PlaybackTiming.SyncState.MATCH_CANDIDATE, now,
                                        "repeated_chorus_disambiguating", active.trackLabel, active.liveLinkOpened);
                                    hit = null;
                                }
                            }
                        }
                        if (hit == null && snap.query.length >= EARLY_QUERY_SAMPLES) {
                            if (active.chorusCandidates == null && !shazamHintFresh) {
                                Matcher.Hit[] chorusCands = matcher.locateCandidates(snap.query, 5, false);
                                if (chorusCands.length >= 2) {
                                    active.chorusCandidates = chorusCands;
                                    active.chorusCapturedAtNs = queryAt;
                                    active.syncTracker.transition(
                                        PlaybackTiming.SyncState.MATCH_CANDIDATE, now,
                                        "repeated_chorus_disambiguating", active.trackLabel, active.liveLinkOpened);
                                }
                            }
                            int initMissLimit = fast ? 1 : (active.chorusCandidates != null ? 2 : 1);
                            boolean runBestEffort = active.initialMisses >= initMissLimit
                                && (durationMs <= 240_000 || (active.initialMisses % 2 == 1) || fast);
                            if (runBestEffort) {
                                int hintSample = -1;
                                if (Double.isFinite(active.shazamOffsetSec)
                                    && active.shazamOffsetSec >= -15.0
                                    && active.shazamClipStartNs > 0L) {
                                    hintSample = Math.max(0, (int) Math.round((active.shazamOffsetSec
                                        + (queryAt - active.shazamClipStartNs) / 1_000_000_000.0) * Matcher.RATE));
                                }
                                // Recover even when repeated hooks keep producing >=2 chorus candidates.
                                hit = matcher.locateBestEffort(snap.query, hintSample);
                                if (hit != null && hit.score < 0.27
                                    && "loop_landmarks".equals(hit.method)
                                    && active.chorusCandidates == null
                                    && active.initialMisses < 3) {
                                    active.chorusCandidates = new Matcher.Hit[]{hit};
                                    active.chorusCapturedAtNs = queryAt;
                                    hit = null;
                                }
                                if (hit == null && snap.query.length >= EARLY_QUERY_SAMPLES) {
                                    MultiHypothesisTracker.ChromaIndex chroma = ensureChromaIndex(active);
                                    if (chroma != null && chroma.numFrames > 0) {
                                        MultiHypothesisTracker.ChromaHit[] cHits = chroma.searchTopK(
                                            snap.query, 3, 0.58, 4 * Matcher.RATE);
                                        for (MultiHypothesisTracker.ChromaHit ch : cHits) {
                                            Matcher.Hit narrowed = matcher.trackRange(
                                                snap.query,
                                                Math.max(0, ch.startSample - 2 * Matcher.RATE),
                                                ch.startSample + 2 * Matcher.RATE,
                                                "chroma_init",
                                                fast ? 0.18 : 0.20,
                                                1.10);
                                            if (narrowed == null) {
                                                narrowed = matcher.trackTempoWarpedRange(
                                                    snap.query,
                                                    Math.max(0, ch.startSample - 3 * Matcher.RATE),
                                                    ch.startSample + 3 * Matcher.RATE,
                                                    "chroma_tempo",
                                                    fast ? 0.19 : 0.21);
                                            }
                                            if (narrowed != null
                                                && (hit == null || narrowed.score > hit.score)) {
                                                hit = narrowed;
                                            }
                                        }
                                        if (hit == null && active.initialMisses >= 2 && cHits.length > 0) {
                                            MultiHypothesisTracker.ChromaHit topCh = cHits[0];
                                            boolean strongDistinctChroma = topCh.cosine >= 0.72
                                                && (cHits.length == 1 || topCh.cosine >= 1.06 * cHits[1].cosine);
                                            if (strongDistinctChroma) {
                                                long chromaAgeNs = active.pendingChromaAtNs > 0L
                                                    ? (queryAt - active.pendingChromaAtNs) : -1L;
                                                if (active.pendingChromaSample >= 0
                                                    && chromaAgeNs >= 200_000_000L
                                                    && chromaAgeNs <= 10_000_000_000L) {
                                                    double projected = active.pendingChromaSample
                                                        + chromaAgeNs * (double) Matcher.RATE / 1_000_000_000.0;
                                                    if (Math.abs(projected - topCh.startSample) <= (750.0 * Matcher.RATE) / 1000.0) {
                                                        hit = new Matcher.Hit(
                                                            topCh.startSample,
                                                            Math.min(0.60, topCh.cosine * 0.55),
                                                            "chroma_consensus");
                                                        active.pendingChromaSample = -1;
                                                    } else {
                                                        active.pendingChromaSample = topCh.startSample;
                                                        active.pendingChromaAtNs = queryAt;
                                                        active.pendingChromaCosine = topCh.cosine;
                                                    }
                                                } else {
                                                    active.pendingChromaSample = topCh.startSample;
                                                    active.pendingChromaAtNs = queryAt;
                                                    active.pendingChromaCosine = topCh.cosine;
                                                }
                                            }
                                        }
                                    }
                                }
                                if (hit == null && (fast || (active.initialMisses >= 2 && (active.initialMisses % 2 == 0)))) {
                                    hit = matcher.locateWithConcertTempoTolerance(snap.query, hintSample);
                                }
                            }
                            active.initialMisses++;
                        } else if (hit == null) {
                            active.initialMisses++;
                        }
                    }
                } else {
                    // Check background zero-network seek detection hint first if fresh.
                    int localSeekSample = active.localSeekHintSample;
                    long localSeekAt = active.localSeekHintAtNs;
                    if (localSeekSample >= 0 && localSeekAt > 0L && end - localSeekAt <= 4_000_000_000L) {
                        active.localSeekHintSample = -1;
                        int projectedSeek = localSeekSample
                            + (int) Math.round((trackAt - localSeekAt) * Matcher.RATE / 1_000_000_000.0);
                        Matcher.Hit seekHintHit = matcher.trackWide(
                            trackInput, Math.max(0, projectedSeek), 3 * Matcher.RATE);
                        if (seekHintHit != null && seekHintHit.score >= 0.26) {
                            hit = seekHintHit;
                        }
                    }
                    // If a large seek candidate is pending, test it BEFORE expectedLast so old speaker echo
                    // on T_old cannot block confirming the new seeked position T_new.
                    if (hit == null && pending != null && end - pending.capturedAtNs <= 4_000_000_000L
                        && Math.abs(pending.shiftFrom(last)) > 500.0) {
                        int expectedPending = (int) Math.round(
                            pending.millisecondsAt(trackAt) * Matcher.RATE / 1000.0);
                        Matcher.Hit pendingHit = matcher.trackWide(
                            trackInput, expectedPending, Matcher.TRACK_RADIUS);
                        if (pendingHit != null && pendingHit.score >= 0.28) {
                            hit = pendingHit;
                        }
                    }
                    if (hit == null) {
                        int expectedLast = (int) Math.round(last.millisecondsAt(trackAt) * Matcher.RATE / 1000.0);
                        hit = matcher.track(trackInput, expectedLast, Matcher.TRACK_RADIUS);
                    }

                    if (hit == null) {
                        if (canRunSpeakerAec && !queryEchoCancelled) {
                            queryEchoCancelled = true;
                            AdaptiveEchoCanceller.Result qRes = cancelEcho6k(
                                active, snap.query, end, aecLagNs);
                            if (qRes.active) {
                                queryInput = qRes.residual;
                                if (!aecActive) {
                                    aecActive = true;
                                    aecErleDb = qRes.erleDb;
                                }
                            }
                        }
                        int expectedQuery = (int) Math.round(last.millisecondsAt(queryAt) * Matcher.RATE / 1000.0);
                        Matcher.Hit wideHit = matcher.trackWide(
                            queryInput, expectedQuery, (5 * Matcher.RATE) / 2);
                        if (wideHit != null) {
                            at = queryAt;
                            hit = wideHit;
                        }
                    }

                    if (hit == null) {
                        if (pending != null && end - pending.capturedAtNs <= 6_000_000_000L
                            && Math.abs(pending.shiftFrom(last)) <= 150.0) {
                            int expectedPending = (int) Math.round(
                                pending.millisecondsAt(trackAt) * Matcher.RATE / 1000.0);
                            Matcher.Hit pendingHit = matcher.track(
                                trackInput, expectedPending, Matcher.TRACK_RADIUS);
                            if (pendingHit != null && pendingHit.score >= 0.30) {
                                hit = pendingHit;
                            }
                        }
                        if (hit == null) {
                            if (canRunSpeakerAec && !queryEchoCancelled) {
                                queryEchoCancelled = true;
                                AdaptiveEchoCanceller.Result qRes = cancelEcho6k(
                                    active, snap.query, end, aecLagNs);
                                if (qRes.active) {
                                    queryInput = qRes.residual;
                                    if (!aecActive) {
                                        aecActive = true;
                                        aecErleDb = qRes.erleDb;
                                    }
                                }
                            }
                            at = queryAt;
                            boolean deepFallback = (active.consecutiveMisses % 3) == 2 || active.sourcePaused;
                            hit = deepFallback
                                ? matcher.locate(queryInput)
                                : matcher.locateLandmarksOnly(queryInput);
                            // Test the freshest trailing 4s slice on any miss so seeks/realignments lock quickly,
                            // while requiring strong confidence so a short slice never jumps onto a repeated chorus.
                            int recentLen = 4 * Matcher.RATE;
                            if (hit == null && queryInput.length > recentLen + Matcher.RATE) {
                                float[] recent = Arrays.copyOfRange(
                                    queryInput, queryInput.length - recentLen, queryInput.length);
                                Matcher.Hit recentHit = deepFallback
                                    ? matcher.locate(recent)
                                    : matcher.locateLandmarksOnly(recent);
                                if (recentHit != null && recentHit.score >= 0.38) {
                                    long recentAt = end - (long) recentLen * 1_000_000_000L / Matcher.RATE;
                                    double recentExpectedMs = 1000.0 * recentHit.start / Matcher.RATE;
                                    double lastAtRecentMs = last.millisecondsAt(recentAt);
                                    if (Math.abs(recentExpectedMs - lastAtRecentMs) <= 5000.0
                                        || recentHit.score >= 0.55) {
                                        at = recentAt;
                                        hit = new Matcher.Hit(recentHit.start, recentHit.score, "recent");
                                    }
                                }
                            }
                            if (hit == null && fast) {
                                Matcher.Hit concertHit = matcher.locateWithConcertTempoTolerance(
                                    queryInput, (int) Math.round(last.millisecondsAt(queryAt) * Matcher.RATE / 1000.0));
                                if (concertHit != null) {
                                    at = queryAt;
                                    hit = concertHit;
                                }
                            }
                        }
                    }
                }
            }

            if (session != active || !active.captureActive) break;
            if (active.paused) continue;

            long matchFinishedNs = System.nanoTime();
            if (last == null && hit != null && (active.downloadedAudio || active.stream != null)
                && matchFinishedNs - end > PlaybackTiming.MAX_MATCH_AGE_NS) {
                // Confirm a slow initial search against current audio before starting the player.
                Snapshot fresh = window.snapshot(TRACKING_SAMPLES, TRACKING_SAMPLES);
                Matcher.Hit staleHit = hit;
                hit = null;
                if (fresh != null && fresh.endNs > end
                    && matchFinishedNs - fresh.endNs <= PlaybackTiming.MAX_CAPTURE_AGE_NS) {
                    long freshAt = clipStartNs(fresh);
                    int expectedSample = staleHit.start + (int) Math.round((freshAt - at)
                        * Matcher.RATE / 1_000_000_000.0);
                    Matcher.Hit refreshed = matcher.trackNear(fresh.query, expectedSample, Matcher.RATE / 3, 0.23);
                    if (refreshed != null) {
                        hit = refreshed;
                        snap = fresh;
                        at = freshAt;
                        end = fresh.endNs;
                    }
                }
            }
            active.lastCheckAtNs = System.nanoTime();
            lastCheck = active.lastCheckAtNs;
            boolean endGuardRejected = false;
            boolean forcePendingJumpConfirm = false;
            Observation candidate = hit == null ? null
                : new Observation(hit.start, at, end, hit.score, snap.timestamped, hit.method);
            if (candidate != null && last != null && durationMs > 0) {
                double shiftMs = candidate.shiftFrom(last);
                double expectedLastMs = last.millisecondsAt(end);
                if (Math.abs(shiftMs) > 10_000.0
                    && active.lastLargeJumpAtNs > 0L
                    && (end - active.lastLargeJumpAtNs) < 12_000_000_000L
                    && candidate.score < 0.58
                    && (Math.abs(shiftMs + active.lastLargeJumpShiftMs) <= 4_000.0
                        || (end - active.lastLargeJumpAtNs) < 2_500_000_000L)) {
                    candidate = null;
                    endGuardRejected = true;
                } else if (expectedLastMs >= durationMs - 12_000 && shiftMs <= -15_000 && candidate.score < 0.32) {
                    candidate = null;
                    endGuardRejected = true;
                } else if (!PlaybackTiming.isPlausibleSeekJump(
                    shiftMs, candidate.score, active.sourcePaused, expectedLastMs, durationMs)) {
                    boolean fullClipCandidate = !"recent".equals(candidate.method);
                    if (fullClipCandidate && candidate.score >= 0.28) {
                        // Allow corroborated two-step confirmation for genuine reverse seeks in noisy rooms
                        // while still rejecting unconfirmed single-frame backward jumps and 4s recent slices.
                        forcePendingJumpConfirm = true;
                    } else {
                        candidate = null;
                        endGuardRejected = true;
                    }
                }
            }
            double residualSumSq = 0.0;
            for (float s : trackInput) residualSumSq += (double) s * s;
            double residualRms = Math.sqrt(residualSumSq / trackInput.length);

            boolean speakerHold = false;
            double speakerHoldScore = 0.0;
            if (speakerOutput && last != null) {
                if (candidate != null) {
                    double shiftFromLast = candidate.shiftFrom(last);
                    if (SpeakerSync.isLikelySpeakerEchoShift(
                        shiftFromLast, advanceMs, speakerLatencyKnown)) {
                        double residualPeak = rawLockScore(matcher, trackInput, last, trackAt);
                        boolean confirmedExternalSignal = aecActive && aecErleDb >= 1.8
                            && (residualPeak >= 0.22 || candidate.score >= 0.30);
                        if (!confirmedExternalSignal) {
                            double holdTol = speakerLatencyKnown ? PlaybackTiming.DEAD_BAND_MS : 15.0;
                            if (Math.abs(shiftFromLast) <= holdTol) {
                                speakerHold = true;
                                speakerHoldScore = candidate.score;
                                candidate = null;
                            } else {
                                candidate = null;
                                if (residualPeak >= 0.18 || (!aecActive && rawLockScore(matcher, snap.tracking, last, trackAt) >= 0.25)) {
                                    speakerHold = true;
                                    speakerHoldScore = Math.max(residualPeak, 0.25);
                                }
                            }
                            if (speakerHold && (speakerHoldScore >= 0.25 || (aecActive && aecErleDb >= 2.0 && residualPeak >= 0.25))) {
                                active.lastRealMatchNs = end;
                            }
                        }
                    }
                } else if (aecActive && aecErleDb >= 2.0 && !endGuardRejected && !quiet) {
                    double residualPeak = rawLockScore(matcher, trackInput, last, trackAt);
                    double rawPeak = rawLockScore(matcher, snap.tracking, last, trackAt);
                    if (SpeakerSync.shouldHoldSpeakerResidual(
                        aecActive, aecErleDb, residualPeak, rawPeak, active.consecutiveMisses)) {
                        speakerHold = true;
                        speakerHoldScore = Math.max(residualPeak, rawPeak);
                        if (speakerHoldScore >= 0.25 || (aecErleDb >= 2.0 && residualPeak >= 0.25)) {
                            active.lastRealMatchNs = end;
                        }
                    }
                }
                if (speakerHold) {
                    active.speakerHoldStreak++;
                    if (active.speakerHoldStreak >= 3
                        && !quiet && (!aecActive || residualRms >= 0.0005)
                        && speakerHoldScore < 0.28) {
                        if (canRunSpeakerAec && !queryEchoCancelled) {
                            queryEchoCancelled = true;
                            AdaptiveEchoCanceller.Result qRes = cancelEcho6k(
                                active, snap.query, end, aecLagNs);
                            if (qRes.active) {
                                queryInput = qRes.residual;
                            }
                        }
                        double expectedQuerySample = last.millisecondsAt(queryAt) * Matcher.RATE / 1000.0;
                        MultiHypothesisTracker.Hypothesis promoted = active.multiTracker.evaluateSeekHypothesis(
                            matcher,
                            ensureChromaIndex(active),
                            queryInput,
                            queryAt,
                            expectedQuerySample,
                            fast,
                            (active.speakerHoldStreak % 6) == 4);
                        if (promoted != null) {
                            int promSample = (int) Math.round(promoted.anchorSample);
                            Matcher.Hit seekHit = new Matcher.Hit(promSample, promoted.smoothedScore, promoted.method);
                            Observation seekObs = new Observation(
                                seekHit.start, queryAt, end, seekHit.score, snap.timestamped, seekHit.method);
                            double seekShift = seekObs.shiftFrom(last);
                            if (Math.abs(seekShift) > 500.0
                                && promoted.smoothedScore >= speakerHoldScore + 0.12
                                && !SpeakerSync.isLikelySpeakerEchoShift(seekShift, advanceMs, speakerLatencyKnown)) {
                                if (!PlaybackTiming.isPlausibleSeekJump(
                                    seekShift, seekObs.score, active.sourcePaused, last.millisecondsAt(end), durationMs)) {
                                    forcePendingJumpConfirm = true;
                                }
                                candidate = seekObs;
                                hit = seekHit;
                                at = queryAt;
                                speakerHold = false;
                                speakerHoldScore = 0.0;
                            }
                        }
                    }
                } else {
                    active.speakerHoldStreak = 0;
                    if (candidate != null) {
                        active.multiTracker.recordPrimary(
                            candidate.sample, candidate.atNs, candidate.score, candidate.method);
                    }
                }
            } else {
                active.speakerHoldStreak = 0;
            }

            final Observation observation = candidate;
            boolean needsConfirmation = false;
            boolean fastLocalRecovery = false;
            if (observation != null && last == null && active.downloadedAudio && observation.score < 0.25) {
                long pendingAge = pending == null ? 0L : end - pending.capturedAtNs;
                double pendingShift = observation.shiftFrom(pending);
                needsConfirmation = !PlaybackTiming.confirmWeakInitialMatch(pendingAge, pendingShift);
                if (needsConfirmation && (pending == null || pendingAge > 4_000_000_000L
                    || Math.abs(pendingShift) > 150.0)) {
                    active.pending = observation;
                }
            } else if (observation != null && last != null) {
                boolean resumeFromSourcePause = active.sourcePaused
                    && (observation.score >= 0.36 || Math.abs(observation.shiftFrom(last)) <= 5000.0);
                double shiftFromLast = observation.shiftFrom(last);
                boolean fastDirectMethod = "track".equals(observation.method)
                    || "track_wide".equals(observation.method)
                    || "track_lowvol".equals(observation.method)
                    || "track_wide_lowvol".equals(observation.method)
                    || "track_near_lowvol".equals(observation.method)
                    || "hint_lowvol".equals(observation.method)
                    || ((fastSync || observation.score >= 0.44)
                        && ("locate".equals(observation.method)
                            || "locate_lm".equals(observation.method)
                            || "recent".equals(observation.method)
                            || "hint_range".equals(observation.method)
                            || "concert_tempo".equals(observation.method)));
                double maxDirectShiftMs = fastSync ? 3_500.0 : 2_000.0;
                double minDirectScore = fastSync ? 0.36 : 0.40;
                boolean chromaSeekConsensus = "chroma_seek".equals(observation.method)
                    && observation.score >= (fastSync ? 0.34 : 0.38);
                if (Math.abs(shiftFromLast) > 10_000.0) {
                    forcePendingJumpConfirm = true;
                }
                boolean directLocalNudge = ("track".equals(observation.method)
                    || "track_wide".equals(observation.method)
                    || "track_lowvol".equals(observation.method)
                    || "track_wide_lowvol".equals(observation.method)
                    || "track_near_lowvol".equals(observation.method))
                    && !speakerOutput
                    && Math.abs(shiftFromLast) <= 400.0
                    && observation.score >= 0.34
                    && active.syncTracker.canApplyCorrection(end, shiftFromLast, fastSync);
                boolean localHighConf = (chromaSeekConsensus && !forcePendingJumpConfirm)
                    || (!forcePendingJumpConfirm && (directLocalNudge || (Math.abs(shiftFromLast) <= maxDirectShiftMs
                        && fastDirectMethod
                        && observation.score >= minDirectScore
                        && active.syncTracker.canApplyCorrection(end, shiftFromLast, fastSync))));
                if ((!resumeFromSourcePause || forcePendingJumpConfirm) && Math.abs(shiftFromLast) > 30.0) {
                    if (localHighConf && Math.abs(shiftFromLast) >= PlaybackTiming.SYNC_TOLERANCE_MS) {
                        fastLocalRecovery = true;
                        active.syncTracker.recordJumpCorrection(
                            end, shiftFromLast, Math.abs(shiftFromLast) >= PlaybackTiming.LARGE_ERROR_MS);
                        if (Math.abs(shiftFromLast) > 10_000.0) {
                            active.lastLargeJumpAtNs = end;
                            active.lastLargeJumpShiftMs = shiftFromLast;
                        }
                    } else {
                        long pendingAge = pending == null ? 0L : end - pending.capturedAtNs;
                        double pendingTolMs = fastSync ? 75.0 : 55.0;
                        boolean matchesPending = pending != null
                            && Math.abs(observation.shiftFrom(pending)) <= pendingTolMs
                            && pendingAge > 0 && pendingAge <= 6_000_000_000L;
                        boolean weakLargeJump = Math.abs(shiftFromLast) > 10_000.0 && observation.score < 0.45;
                        if (!matchesPending || (weakLargeJump && pendingAge < 1_200_000_000L)
                            || !PlaybackTiming.pendingMature(shiftFromLast, pendingAge, speakerOutput, fastSync)
                            || !active.syncTracker.canApplyCorrection(end, shiftFromLast, fastSync)) {
                            needsConfirmation = true;
                            if (!matchesPending) {
                                active.pending = observation;
                            }
                        } else {
                            active.syncTracker.recordJumpCorrection(
                                end, shiftFromLast, Math.abs(shiftFromLast) >= PlaybackTiming.LARGE_ERROR_MS);
                            if (Math.abs(shiftFromLast) > 10_000.0) {
                                active.lastLargeJumpAtNs = end;
                                active.lastLargeJumpShiftMs = shiftFromLast;
                            }
                        }
                    }
                }
            }

            String outcome;
            if (speakerHold) {
                final Observation held = new Observation(
                    last.sample, last.atNs, end, speakerHoldScore, last.timestamped, last.method);
                active.pending = null;
                active.sync = held;
                active.awaitingResync = false;
                active.matching = true;
                active.sourcePaused = false;
                if (!quiet && speakerHoldScore < 0.25 && (!aecActive || aecErleDb < 4.0 || residualRms >= 0.0005)) {
                    if (active.unmatchedMusicStartNs == 0L) active.unmatchedMusicStartNs = end;
                } else if (speakerHoldScore >= 0.25 || (aecActive && aecErleDb >= 2.0 && residualRms < 0.0005)) {
                    active.unmatchedMusicStartNs = 0L;
                    active.lastRealMatchNs = end;
                }
                active.consecutiveMisses = 0;
                active.syncTracker.observeSpeakerHold(end);
                active.uncertain = active.syncTracker.state != PlaybackTiming.SyncState.SYNCED;
                outcome = "speaker_hold";
                active.lastCheckOutcome = outcome;
                long holdSinceReal = active.lastRealMatchNs > 0L
                    ? Math.max(0L, (end - active.lastRealMatchNs) / 1_000_000L) : 0L;
                long holdUnmatched = active.unmatchedMusicStartNs > 0L
                    ? Math.max(0L, (end - active.unmatchedMusicStartNs) / 1_000_000L) : 0L;
                lastIdentityCheckAtMs = maybeTriggerBackgroundIdentityCheck(
                    active, window, fast, !quiet && (fast || holdUnmatched >= 4_500L || holdSinceReal >= 6_000L),
                    holdSinceReal, holdUnmatched, lastIdentityCheckAtMs);
                update(active, () -> {
                    if (active.sync == held && !active.paused) {
                        applySync(active, held);
                    }
                });
            } else if (observation == null || needsConfirmation) {
                boolean lastStillFresh = last != null && end - last.capturedAtNs <= PlaybackTiming.MAX_MATCH_AGE_NS;
                active.matching = lastStillFresh || (quiet && last != null);
                active.uncertain = true;
                if (!quiet) active.consecutiveMisses++;
                active.syncTracker.observeMiss(end, quiet, last != null || active.initialMisses >= 10);
                active.sourcePaused = false;
                if (last != null && active.lastRealMatchNs > 0L) {
                    long msSinceReal = Math.max(0L, (end - active.lastRealMatchNs) / 1_000_000L);
                    long quietExtraNs = active.quietStartNs > 0L ? Math.max(0L, end - active.quietStartNs) : 0L;
                    long msQuietSinceReal = Math.max(0L, (active.quietAccumNs + quietExtraNs) / 1_000_000L);
                    boolean audibleUnmatchedMusic = !quiet && (!aecActive || residualRms >= 0.00045);
                    if (!audibleUnmatchedMusic) {
                        active.unmatchedMusicStartNs = 0L;
                    } else if (active.unmatchedMusicStartNs == 0L) {
                        active.unmatchedMusicStartNs = end;
                    }
                    long msUnmatchedMusic = active.unmatchedMusicStartNs > 0L
                        ? Math.max(0L, (end - active.unmatchedMusicStartNs) / 1_000_000L) : 0L;
                    lastIdentityCheckAtMs = maybeTriggerBackgroundIdentityCheck(
                        active, window, fast, audibleUnmatchedMusic,
                        msSinceReal, msUnmatchedMusic, lastIdentityCheckAtMs);
                    long sameRecordingAt = active.sameRecordingConfirmedAtNs;
                    boolean sameRecordingRecently = sameRecordingAt > 0L && now - sameRecordingAt < 12_000_000_000L;
                    if (!speakerRelock && !active.autoScanTriggered && active.consecutiveMisses >= 6
                        && PlaybackTiming.shouldAutoScanAfterSyncLoss(msSinceReal, msUnmatchedMusic, msQuietSinceReal,
                            fast, shortTrack, speakerOutput, sameRecordingRecently)) {
                        active.autoScanTriggered = true;
                        active.captureActive = false;
                        long unsyncDur = active.devUnsyncStartNs > 0L
                            ? Math.max(0L, (now - active.devUnsyncStartNs) / 1_000_000L)
                            : msSinceReal;
                        devLog("auto_next_scan", "lost_ms=" + msSinceReal
                            + " quiet_ms=" + msQuietSinceReal + " new_music_ms=" + msUnmatchedMusic,
                            active, now, null, null, unsyncDur);
                        update(active, () -> {
                            if (session == active) {
                                startNextSongAutoScan("Sync lost · listening for next song…");
                            }
                        });
                        break;
                    }
                } else if (!quiet && active.startedAtNs > 0L) {
                    if (active.unmatchedMusicStartNs == 0L) active.unmatchedMusicStartNs = end;
                    long preLockUnmatchedMs = Math.max(0L, (end - active.unmatchedMusicStartNs) / 1_000_000L);
                    long preLockSinceStartMs = Math.max(0L, (end - active.startedAtNs) / 1_000_000L);
                    boolean louderCloseMic = Double.isFinite(active.initialPreLockDbfs)
                        && active.lastMicDbfs >= active.initialPreLockDbfs + 8.0
                        && active.initialMisses >= 2;
                    if (preLockUnmatchedMs >= (fast ? 5_000L : 8_000L) || louderCloseMic) {
                        lastIdentityCheckAtMs = maybeTriggerBackgroundIdentityCheck(
                            active, window, fast, true,
                            preLockSinceStartMs, preLockUnmatchedMs, lastIdentityCheckAtMs);
                    }
                }
                if (!quiet && weakMusic && last == null) {
                    if (active.weakMusicStartNs == 0L) active.weakMusicStartNs = end;
                } else if (observation == null && !quiet && weakMusic && last != null
                    && active.weakMusicStartNs == 0L) {
                    active.weakMusicStartNs = end;
                }
                long weakDurMs = active.weakMusicStartNs > 0L
                    ? Math.max(0L, (end - active.weakMusicStartNs) / 1_000_000L) : 0L;
                long continuousQuietMs = active.continuousQuietStartNs > 0L
                    ? Math.max(0L, (end - active.continuousQuietStartNs) / 1_000_000L) : 0L;
                outcome = needsConfirmation ? "needs_confirmation"
                    : (endGuardRejected ? "end_guard_rejected" : (quiet ? "quiet" : "no_match"));
                active.lastCheckOutcome = outcome;
                if (last != null && !lastStillFresh && !quiet) {
                    if (active.devWasSynced) {
                        active.devWasSynced = false;
                        active.devUnsyncStartNs = now;
                        devLog("unsynced",
                            outcome + " dbfs=" + Math.round(active.lastMicDbfs),
                            active, now, null, hit != null ? Double.valueOf(hit.score) : null, 0L);
                    }
                }
                final boolean confirming = needsConfirmation;
                final boolean isHolding = active.syncTracker.state == PlaybackTiming.SyncState.HOLDING;
                final boolean longQuiet = quiet && continuousQuietMs >= 45_000L;
                final boolean sustainedWeak = !quiet && weakMusic && weakDurMs > 8_000L;
                update(active, () -> {
                    if (!active.paused) {
                        if (longQuiet) {
                            status.setText("No music heard · tap Pause if the source stopped");
                        } else if (isHolding || (started && quiet)) {
                            status.setText("Quiet passage · holding position");
                        } else if (sustainedWeak) {
                            status.setText("Music is very quiet · move closer or turn it up");
                        } else {
                            status.setText(started
                                ? (confirming ? "Confirming timing change · still playing" : "Sync uncertain · still playing")
                                : active.downloadedAudio
                                ? "Audio downloaded. No sync match yet. Keep the same recording playing."
                                : "No match yet. Keep the source playing.");
                        }
                    }
                });
            } else {
                boolean wasPausedSource = active.sourcePaused;
                if (isolatedMic) active.speakerRelockUntilNs = 0L;
                active.pending = null;
                active.sync = observation;
                active.awaitingResync = false;
                active.matching = true;
                active.uncertain = false;
                active.sourcePaused = false;
                active.lastRealMatchNs = end;
                active.lastTrailingMatchNs = end;
                active.trailingMisses = 0;
                active.unmatchedMusicStartNs = 0L;
                active.consecutiveMisses = 0;
                active.speakerHoldStreak = 0;
                active.quietStartNs = 0L;
                active.quietAccumNs = 0L;
                active.continuousQuietStartNs = 0L;
                active.weakMusicStartNs = 0L;
                active.identityTracker.onLocalMatch(System.currentTimeMillis());
                if (last == null && !active.hasPreVerifiedIntroShift
                    && Double.isFinite(active.shazamOffsetSec) && active.shazamOffsetSec >= 0.0
                    && active.shazamClipStartNs > 0L) {
                    double shazamAtEndMs = active.shazamOffsetSec * 1000.0
                        + (end - active.shazamClipStartNs) / 1_000_000.0;
                    int introShift = (int) Math.round(shazamAtEndMs - observation.millisecondsAt(end));
                    if (Math.abs(introShift) >= 1500 && Math.abs(introShift) <= 45_000) {
                        active.preVerifiedIntroShiftMs = introShift;
                        active.hasPreVerifiedIntroShift = true;
                        cachedHasIntroShift = true;
                        cachedIntroShiftMs = introShift;
                        final LyricsService.Lyrics rawForRealign = rawFetchedLyrics;
                        if (rawForRealign != null && !rawForRealign.instrumental) {
                            Thread realignThread = new Thread(() -> {
                                if (session != active) return;
                                LyricsService.Lyrics realigned = alignLyricsIfAudioReady(active, rawForRealign);
                                ui.post(() -> {
                                    if (session == active && rawFetchedLyrics == rawForRealign && realigned != null) {
                                        activeLyrics = realigned;
                                        if (lyricsVisible) renderLyricsNow();
                                    }
                                });
                            }, "songsync-lyrics-realign");
                            realignThread.setDaemon(true);
                            realignThread.start();
                        }
                    }
                }
                outcome = "matched";
                active.lastCheckOutcome = outcome;
                Double obsErr = null;
                PcmPlayer curPlayer = pcmPlayer;
                if (started && curPlayer != null) {
                    PlaybackPosition pos = curPlayer.position();
                    obsErr = Double.valueOf(observation.millisecondsAt(pos.atNs) + advanceMs - pos.milliseconds);
                }
                double observedMsAtEnd = observation.millisecondsAt(end);
                double expectedMsAtEnd = last != null ? last.millisecondsAt(end) : observedMsAtEnd;
                double sourceAlignErr = PlaybackTiming.alignmentErrorMs(observedMsAtEnd, expectedMsAtEnd);
                double trackerErr = obsErr != null ? obsErr.doubleValue() : sourceAlignErr;
                double idConf = active.syncTracker.lastIdConfidence > 0.0 ? active.syncTracker.lastIdConfidence : 0.90;
                boolean postJumpPending = fastLocalRecovery || (last != null && Math.abs(sourceAlignErr) > PlaybackTiming.SYNC_TOLERANCE_MS);
                active.syncTracker.observeExternalMatch(
                    end,
                    active.trackLabel.isEmpty() ? "local_track" : active.trackLabel,
                    trackerErr,
                    idConf,
                    observation.score,
                    sigQuality.normalizedScore(),
                    sigQuality.usable,
                    postJumpPending);
                if (started && curPlayer != null && !active.liveLinkOpened
                    && SpeakerSync.isBuiltInSpeakerLabel(curPlayer.routedOutputDevice)
                    && active.syncTracker.state == PlaybackTiming.SyncState.SYNCED
                    && active.syncTracker.verification == PlaybackTiming.VerificationStatus.VERIFIED_SYNCED
                    && obsErr != null && !curPlayer.hasCalibratedOffset) {
                    DeviceCalibration.Profile devProf = deviceCalibration.getOrCreate(
                        curPlayer.routedOutputDevice, curPlayer.outputSampleRate,
                        curPlayer.lowLatency, activeAudioMode.label);
                    double residualWithZeroOffset = obsErr.doubleValue() - curPlayer.activeSpeakerOffsetMs;
                    if (devProf.recordMeasurement(residualWithZeroOffset, true,
                        observation.score, idConf, sigQuality.usable, System.currentTimeMillis())) {
                        prefs().edit().putString("device_cal_profiles_v2", deviceCalibration.toJsonString()).apply();
                        ui.post(this::refreshOutputDeviceStatus);
                    }
                }
                if (!active.devWasSynced) {
                    long unsyncDur = active.devUnsyncStartNs > 0L
                        ? Math.max(0L, (now - active.devUnsyncStartNs) / 1_000_000L) : 0L;
                    active.devWasSynced = true;
                    active.devUnsyncStartNs = 0L;
                    String label = last == null ? "initial_sync" : (wasPausedSource ? "unpaused_resync" : "resynced");
                    devLog(label, observation.method, active, now, obsErr, Double.valueOf(observation.score), unsyncDur);
                } else if (last != null && Math.abs(observation.shiftFrom(last)) > 150.0) {
                    devLog("seek_resync", String.format(Locale.ROOT, "shift=%+.0fms %s", observation.shiftFrom(last), observation.method),
                        active, now, obsErr, Double.valueOf(observation.score), 0L);
                }
                update(active, () -> {
                    if (active.sync == observation && !active.paused) {
                        applySync(active, observation);
                    }
                });
                if (fast && !quiet && started) {
                    lastIdentityCheckAtMs = maybeTriggerBackgroundIdentityCheck(
                        active, window, true, true, 0L, 0L, lastIdentityCheckAtMs);
                }
            }

            JSONObject checkEvent = new JSONObject();
            try {
                checkEvent.put("outcome", outcome);
                checkEvent.put("mic_dbfs", Math.round(active.lastMicDbfs * 10.0) / 10.0);
                checkEvent.put("capture_age_ms", active.lastCaptureAgeMs);
                checkEvent.put("aec_active", aecActive);
                if (aecActive) {
                    checkEvent.put("aec_erle_db", Math.round(aecErleDb * 10.0) / 10.0);
                }
                if (hit != null) {
                    checkEvent.put("method", hit.method);
                    checkEvent.put("score", Math.round(hit.score * 1000.0) / 1000.0);
                    if (last != null) {
                        double shift = (1000.0 * hit.start / Matcher.RATE + (end - at) / 1_000_000.0)
                            - last.millisecondsAt(end);
                        checkEvent.put("shift_ms", Math.round(shift));
                    }
                } else if (speakerHold) {
                    checkEvent.put("score", Math.round(speakerHoldScore * 1000.0) / 1000.0);
                }
                PcmPlayer activePlayer = pcmPlayer;
                if (started && activePlayer != null) {
                    checkEvent.put("output_sample_rate", activePlayer.outputSampleRate);
                    checkEvent.put("output_low_latency", activePlayer.lowLatency);
                    if (activePlayer.hasCalibratedOffset) {
                        checkEvent.put("speaker_calibration_ms", activePlayer.calibratedSpeakerOffsetMs);
                    }
                    checkEvent.put("speaker_auto_offset_ms", active.autoSpeakerOffsetMs);
                    checkEvent.put("speaker_active_offset_ms", activePlayer.activeSpeakerOffsetMs);
                    checkEvent.put("speaker_probe_state", active.speakerProbeState);
                }
                Double absErrMs = null;
                if (started && activePlayer != null && observation != null && !needsConfirmation) {
                    PlaybackPosition pos = activePlayer.position();
                    double err = observation.millisecondsAt(pos.atNs) + advanceMs - pos.milliseconds;
                    absErrMs = err;
                    checkEvent.put("error_ms", Math.round(err));
                }
                active.recordCheckStat(outcome, hit != null ? hit.score : Double.NaN, absErrMs, active.consecutiveMisses);
            } catch (JSONException ignored) {
            }
            active.recordEvent("check", checkEvent);
            if (devMode) {
                try {
                    JSONObject devCheck = new JSONObject(checkEvent.toString());
                    devCheck.put("event", "dev_check");
                    devCheck.put("session_id", active.sessionId);
                    devCheck.put("session_age_ms", Math.max(0L, (now - active.startedAtNs) / 1_000_000L));
                    devCheck.put("source_paused", active.sourcePaused);
                    writeSyncEvent(devCheck);
                } catch (JSONException ignored) {
                }
            }
        }
    }

    private long maybeTriggerBackgroundIdentityCheck(
        Session active,
        Window window,
        boolean fast,
        boolean audibleExternal,
        long msSinceReal,
        long msUnmatchedMusic,
        long prevCheckAtMs
    ) {
        String lockKey = effectiveLockKey(active);
        boolean louderCloseMic = !started && Double.isFinite(active.initialPreLockDbfs)
            && active.lastMicDbfs >= active.initialPreLockDbfs + 8.0 && active.initialMisses >= 2;
        boolean allowPreStart = !started && (msUnmatchedMusic >= (fast ? 2_500L : 8_000L) || louderCloseMic);
        boolean effectiveAudible = audibleExternal
            || (!started && msUnmatchedMusic >= 15_000L && active.lastMicDbfs >= -56.0);
        if ((!started && !allowPreStart) || !effectiveAudible || active.autoScanTriggered || lockKey.isEmpty()) {
            return prevCheckAtMs;
        }
        if (active.identityTracker.confirmedKey().isEmpty()) {
            active.identityTracker.confirm(lockKey, System.currentTimeMillis());
        }
        boolean hasPendingCandidate = !active.identityTracker.candidateKey().isEmpty();
        if (!fast && !louderCloseMic && msUnmatchedMusic < 6_000L && msSinceReal < 6_000L) {
            return prevCheckAtMs;
        }
        if (fast && !louderCloseMic && !hasPendingCandidate && msUnmatchedMusic < 2_200L && msSinceReal < 2_800L) {
            return prevCheckAtMs;
        }
        long effectiveSinceReal = Math.max(msSinceReal, msUnmatchedMusic);
        if (louderCloseMic && prevCheckAtMs == 0L) {
            effectiveSinceReal = Math.max(effectiveSinceReal, SongIdentityTracker.MIN_UNMATCHED_FOR_SWITCH_MS);
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs < active.identityBackoffUntilMs) {
            return prevCheckAtMs;
        }
        long delayMs = active.identityTracker.nextCheckDelayMs(
            effectiveSinceReal, audibleExternal, fast, active.shortTrack);
        if (fast && hasPendingCandidate) {
            delayMs = Math.min(delayMs, 1_100L);
        }
        if (nowMs - prevCheckAtMs >= delayMs
            && active.identityCheckInFlight.compareAndSet(false, true)) {
            triggerBackgroundIdentityCheck(active, window, fast, msUnmatchedMusic);
            return nowMs;
        }
        return prevCheckAtMs;
    }

    private void triggerBackgroundIdentityCheck(
        Session active, Window window, boolean fast, long msUnmatchedHint
    ) {
        if (active == null || window == null || session != active || !active.captureActive || active.autoScanTriggered) {
            if (active != null) active.identityCheckInFlight.set(false);
            return;
        }
        int checkSamples = fast && msUnmatchedHint < 5_500L
            ? (msUnmatchedHint > 0L
                ? FAST_RAPID_IDENTITY_CHECK_SAMPLES
                : FAST_IDENTITY_CHECK_SAMPLES)
            : IDENTITY_CHECK_SAMPLES;
        final Window.Clip16k snap16 = window.snapshot16k(checkSamples);
        if (snap16 == null) {
            active.identityCheckInFlight.set(false);
            return;
        }
        final PcmPlayer playerSnap = pcmPlayer;
        final boolean speakerOutput = started && playerSnap != null
            && SpeakerSync.isBuiltInSpeakerLabel(playerSnap.routedOutputDevice);
        final boolean speakerLatencyKnown = speakerOutput
            && (playerSnap.hasCalibratedOffset || "confirmed".equals(active.speakerProbeState));
        final boolean useSpeakerAec = speakerOutput
            && (speakerLatencyKnown || playerSnap.startedPlayingAtNs > 0L);
        final long aecLagNs = speakerLatencyKnown
            ? playerSnap.activeSpeakerOffsetMs * 1_000_000L
            : (useSpeakerAec ? 20_000_000L : 0L);
        final long clipStartNs = snap16.endNs - (long) (snap16.samples.length * 1_000_000_000.0 / OnlineFingerprint.RATE);
        final long seq = active.identityCheckSeq.incrementAndGet();
        final double noiseFloor = active.noiseFloorRms;
        Thread checkThread = new Thread(() -> {
            try {
                if (session != active || !active.captureActive || active.autoScanTriggered) return;
                short[] mic16 = snap16.samples;
                if (useSpeakerAec) {
                    float[] played16 = active.echoBuffer.extractAligned16k(
                        snap16.endNs,
                        mic16.length,
                        aecLagNs,
                        AdaptiveEchoCanceller.PRE_SAMPLES_16K,
                        AdaptiveEchoCanceller.POST_SAMPLES_16K);
                    if (played16 != null) {
                        mic16 = AdaptiveEchoCanceller.cancel16kPcm(
                            mic16,
                            played16,
                            AdaptiveEchoCanceller.PRE_SAMPLES_16K,
                            AdaptiveEchoCanceller.POST_SAMPLES_16K);
                    }
                }
                MultiHypothesisTracker.LocalExplainResult localExplain = null;
                final Matcher localMatcher = cachedMatcher;
                if (localMatcher != null && session == active) {
                    Observation obsSnap = active.sync;
                    int expected6k = obsSnap != null
                        ? Math.max(0, (int) Math.round(obsSnap.millisecondsAt(clipStartNs) * Matcher.RATE / 1000.0))
                        : -1;
                    localExplain = MultiHypothesisTracker.evaluateLocalAudio(
                        mic16, localMatcher, ensureChromaIndex(active), expected6k, obsSnap != null);
                    boolean allowPositionVeto = active.syncTracker.state != PlaybackTiming.SyncState.NO_MATCH
                        && (msUnmatchedHint < 8_000L || localExplain.waveformScore >= 0.36);
                    if (localExplain.kind == MultiHypothesisTracker.LocalExplainKind.EXPLAINED_CURRENT_POSITION
                        && allowPositionVeto) {
                        active.identityBackoffUntilMs = System.currentTimeMillis() + 3_500L;
                        if (devMode) {
                            devLogStructured("identity_local_veto", "INFO",
                                String.format(Locale.US, "Local gate blocked Shazam (wave=%.2f chroma=%.2f)",
                                    localExplain.waveformScore, localExplain.chromaCosine),
                                active, System.nanoTime(), null, null, 0L, null);
                        }
                        return;
                    }
                    if (localExplain.kind == MultiHypothesisTracker.LocalExplainKind.EXPLAINED_CURRENT_SEEK
                        && (localExplain.waveformScore >= 0.34
                            || (localExplain.waveformScore >= 0.28 && localExplain.chromaCosine >= 0.80))) {
                        active.localSeekHintSample = localExplain.seekSample
                            + (int) Math.round((snap16.endNs - clipStartNs) * Matcher.RATE / 1_000_000_000.0);
                        active.localSeekHintAtNs = snap16.endNs;
                        active.identityBackoffUntilMs = System.currentTimeMillis() + 2_000L;
                        if (devMode) {
                            devLogStructured("identity_local_seek_veto", "INFO",
                                String.format(Locale.US, "Local gate found same-song seek @ %.1fs (wave=%.2f chroma=%.2f)",
                                    localExplain.seekSample / (double) Matcher.RATE,
                                    localExplain.waveformScore,
                                    localExplain.chromaCosine),
                                active, System.nanoTime(), null, null, 0L, null);
                        }
                        return;
                    }
                }
                OnlineService.Recognition primary = OnlineService.recognizeDetails(
                    prepareLookupClip(mic16, noiseFloor, fast),
                    () -> session == active && active.captureActive && !active.autoScanTriggered);
                final OnlineService.Recognition rec = primary == null && mic16 != snap16.samples
                    && msUnmatchedHint >= 5_500L && session == active && active.captureActive && !active.autoScanTriggered
                    ? OnlineService.recognizeDetails(
                        prepareLookupClip(snap16.samples, noiseFloor, fast),
                        () -> session == active && active.captureActive && !active.autoScanTriggered)
                    : primary;
                if (!active.identityTracker.acceptSequence(seq)) return;
                if (session != active || active.autoScanTriggered) return;
                if (rec == null || rec.track == null) {
                    if (devMode) {
                        devLogStructured("identity_check_miss", "INFO",
                            "No external song match (fast=" + fast + " aec16=" + useSpeakerAec + ")",
                            active, System.nanoTime(), null, null, 0L, null);
                    }
                    return;
                }
                if (isSelfPlaybackEcho(rec, clipStartNs)) {
                    active.identityBackoffUntilMs = System.currentTimeMillis() + 8_000L;
                    long now = System.nanoTime();
                    if (speakerOutput && msUnmatchedHint >= 5_500L && !active.paused
                        && (active.speakerRelockStartedNs == 0L || now - active.speakerRelockStartedNs > 25_000_000_000L)) {
                        active.speakerRelockStartedNs = now;
                        active.speakerRelockUntilNs = now + 4_700_000_000L;
                        devLog("speaker_relock", "Checking source audio with the phone speaker quiet",
                            active, now, null, null, 0L);
                    }
                    devLogStructured("identity_self_echo", "INFO",
                        "Ignored self-playback echo key=" + rec.track.key + " off=" + rec.offsetSeconds,
                        active, System.nanoTime(), null, null, 0L, null);
                    return;
                }
                if (isSameCoreSong(rec.track, active)) {
                    if (rec.confident && rec.track.key.equals(effectiveLockKey(active))) {
                        active.sameRecordingConfirmedAtNs = System.nanoTime();
                        if (Double.isFinite(rec.offsetSeconds) && rec.offsetSeconds >= 0.0) {
                            if (!started) {
                                active.shazamOffsetSec = rec.offsetSeconds;
                                active.shazamClipStartNs = clipStartNs;
                            } else if (msUnmatchedHint >= 2_200L) {
                                double shiftSec = active.hasPreVerifiedIntroShift
                                    ? active.preVerifiedIntroShiftMs / 1000.0 : 0.0;
                                double positionAtEnd = rec.offsetSeconds - shiftSec
                                    + (snap16.endNs - clipStartNs) / 1_000_000_000.0;
                                active.localSeekHintSample = (int) Math.round(positionAtEnd * Matcher.RATE);
                                active.localSeekHintAtNs = snap16.endNs;
                            }
                        }
                    }
                    active.identityBackoffUntilMs = System.currentTimeMillis() + 7_000L;
                    if (devMode) {
                        devLogStructured("identity_version_hold", "INFO",
                            "Held current song instead of switching to variant: " + rec.track.displayName(),
                            active, System.nanoTime(), null, null, 0L, null);
                    }
                    return;
                }
                active.identityBackoffUntilMs = 0L;
                SongIdentityTracker.Decision decision = active.identityTracker.onOnlineResult(
                    seq,
                    rec.track.key,
                    rec.confident,
                    rec.offsetSeconds,
                    clipStartNs / 1_000_000L,
                    System.currentTimeMillis(),
                    fast,
                    !started && active.lastRealMatchNs == 0L);
                if (decision == SongIdentityTracker.Decision.CANDIDATE && devMode) {
                    devLogStructured("identity_candidate", "INFO",
                        "Candidate song=" + rec.track.displayName() + " key=" + rec.track.key
                            + " count=" + active.identityTracker.candidateCount()
                            + " confident=" + rec.confident,
                        active, System.nanoTime(), null, null, 0L, null);
                } else if (decision == SongIdentityTracker.Decision.SWITCH && !active.autoScanTriggered) {
                    active.autoScanTriggered = true;
                    active.captureActive = false;
                    devLogStructured("identity_switch", "INFO",
                        "Verified song change -> " + rec.track.displayName() + " key=" + rec.track.key,
                        active, System.nanoTime(), null, null, 0L, null);
                    update(active, () -> {
                        if (session == active) {
                            switchToRecognizedTrack(rec, clipStartNs,
                                "Song changed to " + rec.track.displayName() + " · switching…");
                        }
                    });
                }
            } catch (IOException | RuntimeException error) {
                String msg = error.getMessage();
                if (msg != null && msg.contains("429")) {
                    active.identityBackoffUntilMs = System.currentTimeMillis() + 18_000L;
                }
                if (devMode) {
                    devLogStructured("identity_check_error", "WARNING",
                        msg, active, System.nanoTime(), null, null, 0L, null);
                }
            } finally {
                active.identityCheckInFlight.set(false);
            }
        }, "songsync-identity-check");
        checkThread.setDaemon(true);
        checkThread.start();
    }

    private AdaptiveEchoCanceller.Result cancelEcho6k(
        Session active, float[] mic6k, long endNs, long aecLagNs
    ) {
        if (active == null || mic6k == null || mic6k.length == 0) {
            return new AdaptiveEchoCanceller.Result(false, mic6k, 0.0);
        }
        float[] played = active.echoBuffer.extractAligned(
            endNs,
            mic6k.length,
            aecLagNs,
            AdaptiveEchoCanceller.PRE_SAMPLES_6K,
            AdaptiveEchoCanceller.POST_SAMPLES_6K);
        if (played == null) {
            return new AdaptiveEchoCanceller.Result(false, mic6k, 0.0);
        }
        return AdaptiveEchoCanceller.cancel6k(
            mic6k, played, AdaptiveEchoCanceller.PRE_SAMPLES_6K, AdaptiveEchoCanceller.POST_SAMPLES_6K);
    }

    private static MultiHypothesisTracker.ChromaIndex ensureChromaIndex(Session active) {
        AudioInput.Decoded decoded = active == null ? null : active.decoded;
        if (decoded == null || decoded.matching == null) return null;
        MultiHypothesisTracker.ChromaIndex cached = active.chromaIndex;
        if (cached != null) return cached;
        synchronized (active) {
            if (active.chromaIndex == null) {
                active.chromaIndex = MultiHypothesisTracker.ChromaIndex.build(decoded.matching);
            }
            return active.chromaIndex;
        }
    }

    private static boolean isSameCoreSong(OnlineService.Track candidate, Session active) {
        if (candidate == null || active == null) return false;
        String candTitle = normalizeCoreTitle(candidate.title);
        if (candTitle.isEmpty()) return false;
        if (active.discoveredTrack != null) {
            String curTitle = normalizeCoreTitle(active.discoveredTrack.title);
            if (!curTitle.isEmpty()) {
                if (!candTitle.equals(curTitle)) return false;
                String candArtist = normalizeCoreArtist(candidate.artist);
                String curArtist = normalizeCoreArtist(active.discoveredTrack.artist);
                return candArtist.isEmpty() || curArtist.isEmpty()
                    || candArtist.contains(curArtist) || curArtist.contains(candArtist);
            }
        }
        String labelNorm = normalizeCoreTitle(active.trackLabel);
        return candTitle.length() >= 4 && !labelNorm.isEmpty() && labelNorm.contains(candTitle);
    }

    private static String normalizeCoreTitle(String raw) {
        if (raw == null) return "";
        String stripped = raw.replaceAll("\\s*[(\\[](?i:remaster|live|acoustic|clean|explicit|deluxe|radio|edit|version|mono|stereo|feat\\.?|ft\\.?)[^)\\]]*[)\\]]", " ");
        stripped = stripped.replaceAll("(?i)\\s+-\\s+(?:remaster|live|acoustic|clean|explicit|deluxe|radio edit|single version).*$", " ");
        return stripped.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
    }

    private static String normalizeCoreArtist(String raw) {
        if (raw == null) return "";
        String first = raw.split("(?i)\\s*(?:,|&|feat\\.|ft\\.| x )\\s*")[0];
        return first.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
    }

    private static double rawLockScore(
        Matcher matcher, float[] tracking, Observation last, long trackAt
    ) {
        int expectedLast = (int) Math.round(last.millisecondsAt(trackAt) * Matcher.RATE / 1000.0);
        int radius = (20 * Matcher.RATE) / 1000;
        Matcher.Profile profile = matcher.correlationProfile(tracking, expectedLast, radius, radius);
        if (profile == null || profile.scores.length == 0) return 0.0;
        double best = 0.0;
        for (double s : profile.scores) {
            if (s > best) best = s;
        }
        return best;
    }

    private void runPassiveEchoProbe(
        Session active,
        PcmPlayer player,
        Matcher matcher,
        float[] tracking,
        Observation last,
        long endNs,
        long nowNs
    ) {
        int curAdvance = advanceMs;
        if ("idle".equals(active.speakerProbeState)) {
            if (nowNs - player.startedPlayingAtNs >= 2_500_000_000L && curAdvance == 0) {
                active.probeStartAdvanceMs = curAdvance;
                active.speakerProbeState = "sampling";
            } else {
                return;
            }
        }
        if (("sampling".equals(active.speakerProbeState) || "verifying".equals(active.speakerProbeState))
            && curAdvance != active.probeStartAdvanceMs) {
            if ("verifying".equals(active.speakerProbeState)) {
                active.autoSpeakerOffsetMs = 0;
            }
            active.speakerProbeState = "failed";
            return;
        }
        if ("sampling".equals(active.speakerProbeState)) {
            long playbackAudioStartNs = player.startedPlayingAtNs + 200_000_000L;
            long postNs = endNs - playbackAudioStartNs;
            if (postNs < 2_000_000_000L) return;
            int probeLen = (int) Math.min(tracking.length, (postNs * Matcher.RATE) / 1_000_000_000L);
            if (probeLen < 2 * Matcher.RATE) return;
            float[] slice = probeLen == tracking.length
                ? tracking
                : Arrays.copyOfRange(tracking, tracking.length - probeLen, tracking.length);
            long sliceAt = endNs - (long) slice.length * 1_000_000_000L / Matcher.RATE;
            int expectedProbe = (int) Math.round(last.millisecondsAt(sliceAt) * Matcher.RATE / 1000.0);
            Matcher.Profile prof = matcher.correlationProfile(
                slice, expectedProbe, (320 * Matcher.RATE) / 1000, (120 * Matcher.RATE) / 1000);
            if (prof == null) return;
            SpeakerSync.PassiveEchoProbe.EchoPeak peak =
                SpeakerSync.PassiveEchoProbe.detectEchoPeak(
                    prof.scores, prof.start, expectedProbe, Matcher.RATE);
            if (peak == null) return;
            if (active.probeFirstAtNs == 0L) {
                active.probeFirstLagMs = peak.lagMs;
                active.probeFirstAtNs = nowNs;
            } else if (nowNs - active.probeFirstAtNs >= 1_200_000_000L) {
                if (Math.abs(peak.lagMs - active.probeFirstLagMs) <= 8) {
                    int avgLag = (int) Math.round(0.5 * (peak.lagMs + active.probeFirstLagMs));
                    active.autoSpeakerOffsetMs = avgLag;
                    active.speakerProbeState = "verifying";
                    active.probeVerifyStartNs = nowNs;
                    JSONObject ev = new JSONObject();
                    try {
                        ev.put("lag_ms", avgLag);
                        ev.put("score", Math.round(peak.score * 1000.0) / 1000.0);
                    } catch (JSONException ignored) {
                    }
                    active.recordEvent("speaker_probe", ev);
                } else {
                    active.probeFirstLagMs = peak.lagMs;
                    active.probeFirstAtNs = nowNs;
                }
            }
        } else if ("verifying".equals(active.speakerProbeState)) {
            if (nowNs - active.probeVerifyStartNs < 2_500_000_000L
                || Math.abs(player.cursorRemainingMs) >= 2.0) {
                return;
            }
            int verifyLen = Math.min(tracking.length, 2 * Matcher.RATE);
            float[] slice = verifyLen == tracking.length
                ? tracking
                : Arrays.copyOfRange(tracking, tracking.length - verifyLen, tracking.length);
            long sliceAt = endNs - (long) slice.length * 1_000_000_000L / Matcher.RATE;
            int expectedVerify = (int) Math.round(last.millisecondsAt(sliceAt) * Matcher.RATE / 1000.0);
            Matcher.Profile prof = matcher.correlationProfile(
                slice, expectedVerify, (320 * Matcher.RATE) / 1000, (120 * Matcher.RATE) / 1000);
            if (prof != null && SpeakerSync.PassiveEchoProbe.verifyOffsetEliminatedEcho(
                prof.scores, prof.start, expectedVerify, active.autoSpeakerOffsetMs, Matcher.RATE)) {
                active.speakerProbeState = "confirmed";
                JSONObject ev = new JSONObject();
                try {
                    ev.put("lag_ms", active.autoSpeakerOffsetMs);
                } catch (JSONException ignored) {
                }
                active.recordEvent("speaker_probe_confirmed", ev);
            } else {
                active.autoSpeakerOffsetMs = 0;
                active.speakerProbeState = "failed";
                active.recordEvent("speaker_probe_reverted", new JSONObject());
            }
        }
    }

    private void update(Session active, Runnable work) {
        ui.post(() -> {
            if (session == active) work.run();
        });
    }

    private static String friendlyErrorMessage(String fallback, Throwable error) {
        if (error == null) return fallback;
        Throwable current = error;
        while (current != null) {
            if (current instanceof UnknownHostException
                || current instanceof SocketTimeoutException
                || current instanceof ConnectException
                || current instanceof SSLException) {
                return "No internet connection or request timed out. Check your connection and try again.";
            }
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("unable to resolve host")
                    || lower.contains("timed out")
                    || lower.contains("timeout")
                    || lower.contains("failed to connect")
                    || lower.contains("network is unreachable")
                    || lower.contains("connection abort")
                    || lower.contains("connection reset")) {
                    return "No internet connection or request timed out. Check your connection and try again.";
                }
                if (lower.contains("http 429") || lower.contains("too many requests")) {
                    return "Service is busy right now. Wait a moment and try again.";
                }
                if (lower.contains("http 500") || lower.contains("http 502")
                    || lower.contains("http 503") || lower.contains("http 504")) {
                    return "The music service is temporarily unavailable. Try again shortly.";
                }
                if (lower.contains("skipping explicit version")
                    || lower.contains("skipping untagged explicit")
                    || lower.contains("age-restricted video in clean mode")
                    || lower.contains("no clean version")) {
                    return "No clean version was found for this explicit track.";
                }
                if (lower.contains("built-in downloader failed")
                    || lower.contains("http error")
                    || lower.contains("the server returned http")
                    || lower.contains("didn’t supply playable audio")
                    || lower.contains("didn't supply playable audio")
                    || lower.contains("duplicated audio segments")
                    || lower.contains("stopped before returning audio")
                    || lower.contains("unexpected response")) {
                    return "Couldn’t download a playable recording for this song. Try another song or choose an audio file.";
                }
                if (lower.contains("at least 6 seconds")
                    || lower.contains("longer than 12 minutes")
                    || lower.contains("no playable audio")
                    || lower.contains("no channels")
                    || lower.contains("unsupported pcm encoding")
                    || lower.contains("unsupported audio sample rate")
                    || lower.contains("couldn’t open the microphone")
                    || lower.contains("couldn't open the microphone")
                    || lower.contains("microphone recording stopped")) {
                    return msg;
                }
            }
            current = current.getCause();
        }
        return fallback;
    }

    private String syncStatusText(Session active, PcmPlayer player, boolean adjusting) {
        if (!devMode) {
            if (active != null && active.liveLinkOpened) {
                return "Opened in external app · sync not verified";
            }
            if (active != null && active.syncTracker != null
                && active.syncTracker.state != PlaybackTiming.SyncState.SYNCED) {
                if (active.syncTracker.state == PlaybackTiming.SyncState.HOLDING) {
                    long qMs = active.continuousQuietStartNs > 0L
                        ? Math.max(0L, (System.nanoTime() - active.continuousQuietStartNs) / 1_000_000L) : 0L;
                    return qMs >= 45_000L
                        ? "No music heard · tap Pause if the source stopped"
                        : "Quiet passage · holding position";
                }
                if (active.syncTracker.state == PlaybackTiming.SyncState.DRIFT_DETECTED
                    || active.syncTracker.state == PlaybackTiming.SyncState.RESYNCING) {
                    return "Adjusting sync…";
                }
                if (active.syncTracker.state == PlaybackTiming.SyncState.NO_MATCH) {
                    return "Lost the song · keep it playing nearby";
                }
                return "Checking sync…";
            }
            if (player != null && SpeakerSync.isBuiltInSpeakerLabel(player.routedOutputDevice)) {
                boolean known = player.hasCalibratedOffset
                    || (active != null && "confirmed".equals(active.speakerProbeState));
                if (known) {
                    return adjusting ? "Adjusting sync · speaker" : "In sync · speaker";
                }
                return adjusting ? "Adjusting sync · speaker" : "In sync · speaker (not calibrated)";
            }
            return adjusting ? "Adjusting sync…" : "In sync";
        }
        String hqTag = active != null && active.stream != null ? " · streaming"
            : (active != null && active.hqUpgraded ? " · HQ" : "");
        if (active != null && active.liveLinkOpened) {
            return "Sync unverified · live link" + hqTag;
        }
        if (active != null && active.syncTracker != null
            && active.syncTracker.state != PlaybackTiming.SyncState.SYNCED) {
            if (active.syncTracker.state == PlaybackTiming.SyncState.HOLDING) {
                return "Holding position (quiet)" + hqTag;
            }
            if (active.syncTracker.state == PlaybackTiming.SyncState.DRIFT_DETECTED) {
                return "Drift detected · recovering…" + hqTag;
            }
            if (active.syncTracker.state == PlaybackTiming.SyncState.RESYNCING) {
                return "Resyncing…" + hqTag;
            }
            if (active.syncTracker.state == PlaybackTiming.SyncState.NO_MATCH) {
                return "Sync lost · no match" + hqTag;
            }
            return "Verifying sync…" + hqTag;
        }
        if (player != null && SpeakerSync.isBuiltInSpeakerLabel(player.routedOutputDevice)) {
            boolean known = player.hasCalibratedOffset
                || (active != null && "confirmed".equals(active.speakerProbeState));
            if (known) {
                return adjusting
                    ? "Adjusting timing · speaker" + hqTag
                    : String.format(Locale.ROOT, "In sync · speaker (%+d ms)%s",
                        player.activeSpeakerOffsetMs, hqTag);
            }
            return adjusting
                ? "Adjusting timing · speaker" + hqTag
                : "In sync · speaker (uncalibrated)" + hqTag;
        }
        return (adjusting ? "Adjusting timing…" : "In sync") + hqTag;
    }

    private void applySync(Session active, Observation observation) {
        if (!hasCurrentMatch(active, observation, System.nanoTime())) return;
        PcmPlayer activePlayer = pcmPlayer;
        if (activePlayer == null) {
            if (active.stream != null) {
                AudioInput.Decoded buffered = active.stream.audio;
                if (buffered == null || !AudioInput.hasStreamingHeadroom(
                    buffered, observation.millisecondsAt(System.nanoTime()) + advanceMs)) {
                    setTextIfChanged(status, "Buffering the matched section…");
                    return;
                }
            }
            preparePlayer(active);
            return;
        }
        if (started) {
            if (active.liveLinkOpened) {
                setTextIfChanged(status, syncStatusText(active, activePlayer, false));
                return;
            }
            PlaybackPosition current = readPlaybackPosition(activePlayer);
            int expected = PlaybackTiming.targetMs(
                observation.millisecondsAt(current.atNs) + advanceMs,
                activePlayer.durationMs());
            double error = expected - current.milliseconds;
            int largeErr = (fastModeEnabled || active.fastMode || active.shortTrack)
                ? PlaybackTiming.FAST_LARGE_ERROR_MS
                : PlaybackTiming.LARGE_ERROR_MS;
            if (Math.abs(error) >= largeErr
                || System.nanoTime() - activePlayer.lastJumpAtNs < 500_000_000L) {
                status.setText("Realigning playback…");
            } else if (Math.abs(error) > PlaybackTiming.DEAD_BAND_MS
                || Math.abs(activePlayer.currentSpeed - 1.0f) > 0.001f) {
                status.setText(syncStatusText(active, activePlayer, true));
            } else {
                setTextIfChanged(status, syncStatusText(active, activePlayer, false));
            }
        }
    }

    private static boolean hasCurrentMatch(Session active, Observation observation, long now) {
        return active.matching && !active.paused && observation != null
            && now - observation.capturedAtNs <= PlaybackTiming.MAX_MATCH_AGE_NS;
    }

    private PlaybackPosition readPlaybackPosition(PcmPlayer activePlayer) {
        return activePlayer.position();
    }

    private void preparePlayer(Session active) {
        AudioInput.Decoded decoded = active.decoded;
        if (decoded == null) return;
        try {
            PcmPlayer player = new PcmPlayer(active, decoded);
            pcmPlayer = player;
            started = true;
            if (active.lockedRecordingKey.isEmpty() && active.discoveredTrack != null
                && active.discoveredTrack.key != null && !active.discoveredTrack.key.isEmpty()) {
                active.lockedRecordingKey = active.discoveredTrack.key;
            }
            String confirmKey = effectiveLockKey(active);
            if (!confirmKey.isEmpty()) {
                active.identityTracker.confirm(confirmKey, System.currentTimeMillis());
            }
            if (active.firstLockAtNs == 0L) active.firstLockAtNs = System.nanoTime();
            active.syncTracker.onPlaybackStarted(
                active.trackLabel.isEmpty() ? trackLabel : active.trackLabel,
                System.nanoTime(), active.liveLinkOpened);
            if (!active.startLogged) {
                active.startLogged = true;
                Observation initial = active.sync;
                OnlineService.Track histTrack = active.discoveredTrack != null
                    ? active.discoveredTrack
                    : new OnlineService.Track(
                        selectedTitle.isEmpty() ? trackLabel : selectedTitle,
                        selectedArtist, active.lockedRecordingKey, null);
                recordHistory(
                    HistoryEntry.EventType.SYNC_STARTED,
                    histTrack,
                    active.audioSource(),
                    initial != null ? initial.method : "started",
                    initial != null ? initial.score : active.syncTracker.lastIdConfidence);
                JSONObject startEvent = new JSONObject();
                try {
                    startEvent.put("event", "session_start");
                    startEvent.put("session_id", active.sessionId);
                    startEvent.put("started_at_unix_ms", System.currentTimeMillis());
                    startEvent.put("preview", versionName);
                    startEvent.put("track", active.trackLabel.isEmpty() ? trackLabel : active.trackLabel);
                    startEvent.put("source", active.audioSource());
                    if (active.stream != null) {
                        startEvent.put("stream_buffered_to_ms", player.audio.bufferedEndMs());
                        startEvent.put("stream_duration_ms", player.durationMs());
                        startEvent.put("stream_transfer_complete", active.stream.done);
                    }
                    if (active.readyAtNs > active.startedAtNs) {
                        startEvent.put("prepare_ms", (active.readyAtNs - active.startedAtNs) / 1_000_000L);
                    }
                    startEvent.put("initial_lock_ms", Math.max(0L, (active.firstLockAtNs - active.startedAtNs) / 1_000_000L));
                    if (initial != null) {
                        startEvent.put("initial_method", initial.method);
                        startEvent.put("initial_score", Math.round(initial.score * 1000.0) / 1000.0);
                    }
                    if (active.micSampleRate > 0) {
                        startEvent.put("mic_sample_rate", active.micSampleRate);
                        startEvent.put("mic_audio_source", active.micAudioSource);
                    }
                    startEvent.put("output_sample_rate", player.outputSampleRate);
                    startEvent.put("output_low_latency", player.lowLatency);
                    if (!player.routedOutputDevice.isEmpty()) {
                        startEvent.put("routed_output_device", player.routedOutputDevice);
                    }
                    if (player.hasCalibratedOffset) {
                        startEvent.put("speaker_calibration_ms", player.calibratedSpeakerOffsetMs);
                    }
                    writeSyncEvent(startEvent);
                } catch (JSONException ignored) {
                }
            }
            pause.setEnabled(true);
            refreshUiStatus();
            markIssue.setEnabled(true);
            if (active.file != null && cachedDownloadedFile != null
                && active.file.equals(Uri.fromFile(cachedDownloadedFile))
                && cachedHqUpgraded && cachedHqDecoded != null) {
                player.upgradeAudio(cachedHqDecoded, cachedHqShiftSamples6k);
                active.hqUpgraded = true;
            }
            status.setText(active.paused ? "Sync paused · playing" : syncStatusText(active, player, false));
            if (lyricsVisible) renderLyricsNow();
            if (!active.hqUpgraded) {
                startHqUpgrade(active);
            }
        } catch (RuntimeException error) {
            finishSession("Android couldn’t start playback.");
        }
    }

    private final class PcmPlayer {
        private final Session active;
        private volatile AudioInput.Decoded audio;
        private volatile AudioInput.Decoded pendingHqAudio;
        private volatile double pendingHqOffsetMs;
        private volatile double hqOffsetMs;
        private final AudioTrack track;
        private final int outputSampleRate;
        private final boolean lowLatency;
        private final int bufferFrames;
        private final int blockFrames;
        private final Object trackLock = new Object();
        private final Thread thread;
        private boolean released;
        private volatile boolean stopped;
        final float[] outputVizSamples = new float[256];
        volatile long outputVizAtNs;
        final long startedPlayingAtNs;
        volatile double anchorMs;
        volatile long anchorNs;
        volatile float currentSpeed = 1.0f;
        volatile boolean anchorTimestamped;
        volatile long lastJumpAtNs;
        volatile int jumpCount;
        volatile long outputLatencyMs;
        volatile long outputTimestampRawOffsetMs = Long.MIN_VALUE;
        volatile String routedOutputDevice = "";
        volatile boolean hasCalibratedOffset;
        volatile int calibratedSpeakerOffsetMs;
        volatile int activeSpeakerOffsetMs;
        private boolean calibrationLoaded;
        volatile double cursorRemainingMs;
        volatile int underrunCount;
        private final AudioEffects.FadeEnvelope fade;
        private final AudioEffects.BiquadShelfFilter eqFilter;
        private boolean wasPausedOut = true;

        PcmPlayer(Session active, AudioInput.Decoded audio) {
            this.active = active;
            this.audio = audio;
            this.outputSampleRate = nativeOutputSampleRate(audio.sampleRate);
            this.track = openPlaybackTrack(outputSampleRate, audio.channels);
            this.lowLatency = Build.VERSION.SDK_INT >= 26
                && track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
            this.blockFrames = Math.max(1, outputSampleRate / 100);
            this.bufferFrames = track.getBufferSizeInFrames();
            this.fade = new AudioEffects.FadeEnvelope(this.outputSampleRate, 180.0, 120.0);
            this.eqFilter = new AudioEffects.BiquadShelfFilter(activeAudioMode, this.outputSampleRate, audio.channels);
            long now = System.nanoTime();
            this.startedPlayingAtNs = now;
            track.play();
            applyChannelRouting(activeChannelRouting);
            AudioDeviceInfo initialRouted = track.getRoutedDevice();
            if (initialRouted != null) {
                this.routedOutputDevice = routedDeviceLabel(initialRouted);
                activeOutputRouteLabel = this.routedOutputDevice;
                refreshSpeakerOffset();
                final String initRoute = this.routedOutputDevice;
                ui.post(() -> loadRouteAdvanceMs(initRoute));
            }
            Observation initial = active.sync;
            this.anchorMs = initial != null ? initial.millisecondsAt(now) + advanceMs + activeSpeakerOffsetMs : 0;
            this.anchorNs = now + activeSpeakerOffsetMs * 1_000_000L;
            this.thread = new Thread(this::playbackLoop, "song-sync playback");
            this.thread.start();
        }

        void setAudioMode(AudioEffects.AudioMode mode) {
            eqFilter.setMode(mode);
        }

        void upgradeAudio(AudioInput.Decoded hqAudio, double shiftMs) {
            if (hqAudio == null || stopped) return;
            this.pendingHqOffsetMs = shiftMs;
            this.pendingHqAudio = hqAudio;
        }

        void upgradeAudio(AudioInput.Decoded hqAudio, int shiftSamples6k) {
            upgradeAudio(hqAudio, 1000.0 * shiftSamples6k / Matcher.RATE);
        }

        @SuppressWarnings("deprecation")
        void applyChannelRouting(ChannelRouting.Mode mode) {
            synchronized (trackLock) {
                if (released || audio.channels != 1) return;
                try {
                    track.setStereoVolume(
                        ChannelRouting.monoLeftGain(mode),
                        ChannelRouting.monoRightGain(mode));
                } catch (IllegalStateException ignored) {
                }
            }
        }

        private void refreshSpeakerOffset() {
            if (!SpeakerSync.isBuiltInSpeakerLabel(routedOutputDevice)) {
                hasCalibratedOffset = false;
                calibratedSpeakerOffsetMs = 0;
                DeviceCalibration.Profile devProf = deviceCalibration.getOrCreate(
                    routedOutputDevice, outputSampleRate, lowLatency, activeAudioMode.label);
                activeSpeakerOffsetMs = devProf.effectiveOffsetMs();
                calibrationLoaded = true;
                return;
            }
            if (!calibrationLoaded) {
                Integer loaded = loadSpeakerCalibrationMs(routedOutputDevice, outputSampleRate, lowLatency);
                hasCalibratedOffset = loaded != null;
                calibratedSpeakerOffsetMs = loaded != null ? loaded.intValue() : 0;
                calibrationLoaded = true;
            }
            if (hasCalibratedOffset) {
                activeSpeakerOffsetMs = calibratedSpeakerOffsetMs;
            } else if (active.autoSpeakerOffsetMs != 0) {
                activeSpeakerOffsetMs = active.autoSpeakerOffsetMs;
            } else {
                DeviceCalibration.Profile devProf = deviceCalibration.getOrCreate(
                    routedOutputDevice, outputSampleRate, lowLatency, activeAudioMode.label);
                activeSpeakerOffsetMs = devProf.activeOffsetMs();
            }
        }

        int durationMs() {
            return audio.durationMs();
        }

        PlaybackPosition position() {
            long now = System.nanoTime();
            double pos = PlaybackTiming.positionAt(anchorMs, anchorNs, currentSpeed, now);
            double clamped = Math.max(0.0, Math.min(durationMs(), pos));
            return new PlaybackPosition(clamped, now, anchorTimestamped);
        }

        int positionMs() {
            return (int) Math.round(position().milliseconds);
        }

        int lyricsPositionMs() {
            PlaybackPosition pos = position();
            double ms = pos.milliseconds;
            if (active.matching) {
                ms = Math.max(0.0, Math.min(durationMs(), ms - advanceMs));
            }
            return (int) Math.round(ms);
        }

        void close() {
            fade.startFadeOut();
            try {
                Thread.sleep(90);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            stopped = true;
            synchronized (trackLock) {
                if (!released) {
                    try {
                        track.pause();
                        track.flush();
                    } catch (IllegalStateException ignored) {
                    }
                }
            }
            if (Thread.currentThread() != thread) {
                try {
                    thread.join(500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void playbackLoop() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            AudioInput.Decoded currentAudio = this.audio;
            int sourceRate = currentAudio.sampleRate;
            int outRate = outputSampleRate;
            int channels = currentAudio.channels;
            PlaybackTiming.SampleCursor cursor = new PlaybackTiming.SampleCursor(sourceRate, outRate);
            PlaybackTiming.OutputClockSmoother clockSmoother = new PlaybackTiming.OutputClockSmoother();
            AudioTimestamp timestamp = new AudioTimestamp();
            AudioInput.Downsampler echoDownsampler;
            try {
                echoDownsampler = new AudioInput.Downsampler(outRate);
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
            final AudioInput.Sink echoSink = active.echoBuffer::write;
            long writtenFrames = 0;
            Observation appliedObservation = null;
            boolean hadValidTimestamp = false;
            int appliedSpeakerOffsetMs = 0;
            double appliedHqOffsetMs = 0.0;
            short[] out = new short[blockFrames * channels];
            double[] eqFrame = new double[2];
            double[] eqPair = new double[2];
            boolean reachedEnd = false;
            boolean wasSourcePaused = false;
            boolean bufferingStream = false;
            AudioInput.Stream stream = active.stream;

            try {
                while (!stopped && session == active) {
                    if (stream != null && stream.audio != null && stream.audio != currentAudio) {
                        currentAudio = stream.audio;
                        this.audio = currentAudio;
                    }
                    AudioInput.Decoded swapPrevAudio = null;
                    double swapPrevFrame = 0.0;
                    int swapPrevRate = sourceRate;
                    boolean hqSwapped = false;
                    AudioInput.Decoded nextHq = this.pendingHqAudio;
                    if (nextHq != null) {
                        this.pendingHqAudio = null;
                        swapPrevAudio = currentAudio;
                        swapPrevFrame = cursor.index();
                        swapPrevRate = sourceRate;
                        currentAudio = nextHq;
                        this.audio = nextHq;
                        this.hqOffsetMs = this.pendingHqOffsetMs;
                        sourceRate = nextHq.sampleRate;
                        cursor = new PlaybackTiming.SampleCursor(sourceRate, outRate);
                        hqSwapped = true;
                    }

                    boolean srcPaused = active.sourcePaused || active.speakerRelockUntilNs > System.nanoTime();
                    boolean holdSteady = active.paused || active.awaitingResync || srcPaused;
                    boolean resumedFromPause = wasSourcePaused && !srcPaused;
                    wasSourcePaused = srcPaused;
                    Observation obs = active.sync;
                    if (obs == null) break;
                    if (stream != null && !srcPaused) {
                        stream.requestThrough((int) obs.millisecondsAt(System.nanoTime()) + 16_000);
                    }

                    AudioDeviceInfo routed = track.getRoutedDevice();
                    if (routed != null) {
                        String label = routedDeviceLabel(routed);
                        if (!label.equals(routedOutputDevice)) {
                            routedOutputDevice = label;
                            activeOutputRouteLabel = label;
                            calibrationLoaded = false;
                            // Revalidate sync verification across output device switches.
                            active.syncTracker.transition(
                                PlaybackTiming.SyncState.VERIFYING, System.nanoTime(),
                                "output_route_changed:" + label, active.trackLabel, active.liveLinkOpened);
                            ui.post(() -> {
                                loadRouteAdvanceMs(label);
                                refreshOutputDeviceStatus();
                            });
                        }
                    }
                    refreshSpeakerOffset();
                    int speakerOffset = activeSpeakerOffsetMs;

                    long now = System.nanoTime();
                    long queuedFrames = Math.max(0L, Math.min(bufferFrames,
                        writtenFrames - (track.getPlaybackHeadPosition() & 0xFFFFFFFFL)));
                    long presentationNs = now + queuedFrames * 1_000_000_000L / outRate + 40_000_000L;
                    int currentUnderruns = track.getUnderrunCount();
                    boolean hasTs = track.getTimestamp(timestamp);
                    if (hasTs && timestamp.nanoTime > 0 && timestamp.framePosition > 0
                        && Math.abs(now - timestamp.nanoTime) < 2_000_000_000L) {
                        long rawPredicted = PlaybackTiming.captureEnd(
                            timestamp.nanoTime, timestamp.framePosition, writtenFrames, outRate);
                        outputTimestampRawOffsetMs = (rawPredicted - now) / 1_000_000L;
                    }
                    long smoothedNs = clockSmoother.update(
                        now, hasTs, timestamp.nanoTime, timestamp.framePosition,
                        writtenFrames, outRate, currentUnderruns);
                    boolean timestamped = smoothedNs >= 0;
                    boolean firstTimestamp = timestamped && !hadValidTimestamp;
                    if (timestamped) {
                        presentationNs = smoothedNs;
                        hadValidTimestamp = true;
                    }

                    if (srcPaused) {
                        if (!wasPausedOut) {
                            fade.startFadeOut();
                            wasPausedOut = true;
                        }
                        if (fade.isSettledSilent()) {
                            Arrays.fill(out, (short) 0);
                        } else {
                            int curIdx = (int) Math.max(0, Math.min(currentAudio.totalFrames - 1, Math.round(cursor.index())));
                            for (int f = 0; f < blockFrames; f++) {
                                double g = fade.nextSampleGain();
                                int frameIdx = Math.min(currentAudio.totalFrames - 1, curIdx + f);
                                for (int c = 0; c < channels; c++) {
                                    out[f * channels + c] = (short) Math.round(currentAudio.sampleAt(frameIdx, c) * g);
                                }
                            }
                        }
                        if (channels >= 2) ChannelRouting.applyToBuffer(out, blockFrames, activeChannelRouting);
                        publishEchoAndViz(echoDownsampler, echoSink, out, blockFrames, channels, now, presentationNs);
                        anchorNs = presentationNs + speakerOffset * 1_000_000L;
                        currentSpeed = 0.0f;
                        anchorTimestamped = timestamped;
                        outputLatencyMs = Math.max(0L, (presentationNs - now) / 1_000_000L);
                    } else {
                        double expectedSourceMs = obs.millisecondsAt(presentationNs) + this.hqOffsetMs;
                        boolean forceRecheck = obs != appliedObservation || firstTimestamp || hqSwapped || resumedFromPause;
                        boolean forceJump = speakerOffset != appliedSpeakerOffsetMs
                            || Math.abs(this.hqOffsetMs - appliedHqOffsetMs) > 0.5
                            || hqSwapped
                            || resumedFromPause;
                        appliedObservation = obs;
                        appliedSpeakerOffsetMs = speakerOffset;
                        appliedHqOffsetMs = this.hqOffsetMs;
                        PlaybackTiming.Block block = cursor.nextBlock(
                            expectedSourceMs, blockFrames, outRate, advanceMs + speakerOffset,
                            holdSteady, forceRecheck, forceJump,
                            fastModeEnabled || active.fastMode || active.shortTrack);

                        boolean needMoreStream = stream != null
                            && block.startFrame + blockFrames * block.step >= currentAudio.totalFrames;
                        if (needMoreStream && currentAudio != stream.audio) {
                            cursor = new PlaybackTiming.SampleCursor(sourceRate, outRate);
                            continue;
                        }
                        if (needMoreStream && !stream.done) {
                            if (!bufferingStream) {
                                bufferingStream = true;
                                update(active, () -> status.setText("Buffering streamed audio…"));
                            }
                            currentSpeed = 0.0f;
                            appliedObservation = null;
                            cursor = new PlaybackTiming.SampleCursor(sourceRate, outRate);
                            try {
                                stream.awaitUpdate();
                            } catch (IOException interrupted) {
                                return;
                            }
                            continue;
                        }
                        if (needMoreStream && stream.error != null) {
                            update(active, () -> finishSession("The audio stream was interrupted."));
                            return;
                        }
                        if (block.startFrame >= currentAudio.totalFrames) {
                            reachedEnd = true;
                            break;
                        }
                        bufferingStream = false;

                        int blendFrames = hqSwapped
                            ? Math.min(blockFrames, Math.round(0.025f * outRate))
                            : (block.jumpFromFrame >= 0 ? Math.min(blockFrames, Math.round(0.012f * outRate)) : 0);
                        if (blendFrames <= 1) blendFrames = 0;
                        if (wasPausedOut) {
                            fade.startFadeIn();
                            wasPausedOut = false;
                        }

                        for (int f = 0; f < blockFrames; f++) {
                            double gain = fade.nextSampleGain();
                            double pos = block.startFrame + f * block.step;
                            int left = (int) Math.floor(pos);
                            if (left < 0 || left >= currentAudio.totalFrames) {
                                for (int c = 0; c < channels; c++) out[f * channels + c] = 0;
                            } else {
                                double frac = pos - left;
                                int right = Math.min(left + 1, currentAudio.totalFrames - 1);
                                AudioInput.Decoded prevSrc = hqSwapped ? swapPrevAudio : currentAudio;
                                double prevStart = hqSwapped ? swapPrevFrame : block.jumpFromFrame;
                                double prevPos = prevStart + f * ((double) swapPrevRate / outRate);
                                int prevLeft = (int) Math.floor(prevPos);
                                double prevFrac = prevPos - prevLeft;
                                int prevRight = Math.min(prevLeft + 1, prevSrc.totalFrames - 1);
                                boolean canBlend = f < blendFrames && prevLeft >= 0 && prevLeft < prevSrc.totalFrames;
                                for (int c = 0; c < channels; c++) {
                                    short s0 = currentAudio.sampleAt(left, c);
                                    short s1 = currentAudio.sampleAt(right, c);
                                    double sample = s0 + (s1 - s0) * frac;
                                    if (canBlend) {
                                        double alpha = 0.5 * (1.0 - Math.cos(Math.PI * f / blendFrames));
                                        short p0 = prevSrc.sampleAt(prevLeft, c);
                                        short p1 = prevSrc.sampleAt(prevRight, c);
                                        double prev = p0 + (p1 - p0) * prevFrac;
                                        sample = (1.0 - alpha) * prev + alpha * sample;
                                    }
                                    eqFrame[c] = sample;
                                }
                                if (channels >= 2) {
                                    eqFilter.processStereoFrame(eqFrame[0], eqFrame[1], eqPair);
                                    for (int c = 0; c < channels; c++) {
                                        double sample = eqPair[c] * gain;
                                        out[f * channels + c] = (short) Math.max(-32768,
                                            Math.min(32767, Math.round(sample)));
                                    }
                                } else {
                                    double sample = eqFilter.processSample(eqFrame[0], 0) * gain;
                                    out[f] = (short) Math.max(-32768, Math.min(32767, Math.round(sample)));
                                }
                            }
                        }
                        if (channels >= 2) ChannelRouting.applyToBuffer(out, blockFrames, activeChannelRouting);
                        publishEchoAndViz(echoDownsampler, echoSink, out, blockFrames, channels, now, presentationNs);

                        anchorMs = Math.max(0.0, 1000.0 * block.startFrame / sourceRate - this.hqOffsetMs);
                        anchorNs = presentationNs + speakerOffset * 1_000_000L;
                        currentSpeed = (float) block.speed;
                        anchorTimestamped = timestamped;
                        outputLatencyMs = Math.max(0L, (presentationNs - now) / 1_000_000L);
                        cursorRemainingMs = cursor.remainingMs();
                        underrunCount = currentUnderruns;
                        if (block.jumpFromFrame >= 0 && !hqSwapped) {
                            lastJumpAtNs = now;
                            jumpCount++;
                            long fromMs = Math.round(1000.0 * block.jumpFromFrame / sourceRate);
                            long toMs = Math.round(1000.0 * block.startFrame / sourceRate);
                            JSONObject jumpEvent = new JSONObject();
                            try {
                                jumpEvent.put("from_ms", fromMs);
                                jumpEvent.put("to_ms", toMs);
                                jumpEvent.put("jump_ms", toMs - fromMs);
                            } catch (JSONException ignored) {
                            }
                            active.recordEvent("jump", jumpEvent);
                        }
                    }

                    int offset = 0;
                    while (offset < out.length && !stopped && session == active) {
                        int wrote = track.write(out, offset, out.length - offset);
                        if (wrote < 0) {
                            if (!stopped && session == active) {
                                update(active, () -> {
                                    if (pcmPlayer == this) finishSession("Android couldn’t play this recording.");
                                });
                            }
                            return;
                        }
                        if (wrote == 0) break;
                        offset += wrote;
                        writtenFrames += wrote / channels;
                    }

                    if (!srcPaused && cursor.index() >= currentAudio.totalFrames
                        && (stream == null || (stream.done && stream.error == null && currentAudio == stream.audio))) {
                        reachedEnd = true;
                        break;
                    }
                }
            } finally {
                synchronized (trackLock) {
                    released = true;
                    try {
                        if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                            track.stop();
                        }
                    } catch (IllegalStateException ignored) {
                    } finally {
                        track.release();
                    }
                }
            }
            if (reachedEnd && !stopped && session == active) {
                update(active, () -> {
                    if (pcmPlayer == this) {
                        startNextSongAutoScan("Song ended · waiting for next song…");
                    }
                });
            }
        }

        private double echoPhase16k;
        private double echoSum16k;
        private int echoCount16k;

        private void publishEchoAndViz(
            AudioInput.Downsampler echoDownsampler,
            AudioInput.Sink echoSink,
            short[] out,
            int blockFrames,
            int channels,
            long now,
            long presentationNs
        ) {
            for (int f = 0; f < blockFrames; f++) {
                float mono = channels == 1 ? out[f] / 32768f : (out[f * 2] + out[f * 2 + 1]) / 65536f;
                try {
                    echoDownsampler.feed(mono, echoSink);
                } catch (IOException ignored) {
                }
                echoSum16k += mono;
                echoCount16k++;
                echoPhase16k += SpeakerSync.EchoBuffer.RATE_16K;
                if (echoPhase16k >= outputSampleRate) {
                    echoPhase16k -= outputSampleRate;
                    active.echoBuffer.write16k((float) (echoSum16k / echoCount16k));
                    echoSum16k = 0.0;
                    echoCount16k = 0;
                }
            }
            long blockEndNs = presentationNs + (long) blockFrames * 1_000_000_000L / outputSampleRate;
            active.echoBuffer.markBlock(blockEndNs);
            active.echoBuffer.markBlock16k(blockEndNs);
            int outVizLen = outputVizSamples.length;
            if (blockFrames > 0) {
                synchronized (outputVizSamples) {
                    for (int i = 0; i < outVizLen; i++) {
                        int f = Math.min(blockFrames - 1, (i * blockFrames) / outVizLen);
                        outputVizSamples[i] = channels == 1
                            ? out[f] / 32768f
                            : (out[f * 2] + out[f * 2 + 1]) / 65536f;
                    }
                    outputVizAtNs = now;
                }
            }
        }
    }

    private static String routedDeviceLabel(AudioDeviceInfo device) {
        int type = device.getType();
        if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == 24) return "built_in_speaker";
        if (type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return "built_in_earpiece";
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET) return "wired_headset";
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) return "wired_headphones";
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return "bluetooth_a2dp";
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return "bluetooth_sco";
        if (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET) return "usb_audio";
        if (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) return "ble_audio";
        return "type_" + type;
    }

    private void loadRouteAdvanceMs(String routeLabel) {
        if (routeLabel == null || routeLabel.isEmpty() || timing == null) return;
        int saved = prefs().getInt("route_advance_ms:" + routeLabel, 0);
        applyAdvanceUi(saved);
    }

    private void applyAdvanceUi(int requested) {
        advanceMs = Math.max(-1500, Math.min(1500, requested));
        if (advanceMs == 0) {
            timing.setText("Timing offset: 0 ms");
        } else if (advanceMs > 0) {
            timing.setText(String.format(Locale.getDefault(), "Reset timing (%d ms earlier)", advanceMs));
        } else {
            timing.setText(String.format(Locale.getDefault(), "Reset timing (%d ms later)", Math.abs(advanceMs)));
        }
        playerOffset.setText(advanceMs == 0 ? "" : String.format(Locale.getDefault(), "%+d ms", advanceMs));
        playerOffset.setImportantForAccessibility(
            advanceMs == 0 ? View.IMPORTANT_FOR_ACCESSIBILITY_NO : View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        playerOffset.setContentDescription(
            advanceMs == 0 ? "" : String.format(Locale.getDefault(), "Timing offset %+d milliseconds", advanceMs));
    }

    private void setAdvance(int requested) {
        applyAdvanceUi(requested);
        String route = activeOutputRouteLabel;
        if (route != null && !route.isEmpty()) {
            prefs().edit().putInt("route_advance_ms:" + route, advanceMs).apply();
        }
        Session active = session;
        if (active != null) {
            if (("sampling".equals(active.speakerProbeState)
                || "verifying".equals(active.speakerProbeState))
                && advanceMs != active.probeStartAdvanceMs) {
                if ("verifying".equals(active.speakerProbeState)) {
                    active.autoSpeakerOffsetMs = 0;
                }
                active.speakerProbeState = "failed";
            }
            JSONObject control = new JSONObject();
            try {
                control.put("action", "advance");
                control.put("advance_ms", advanceMs);
            } catch (JSONException ignored) {
            }
            active.recordEvent("control", control);
            if (started && active.matching) applySync(active, active.sync);
        }
    }

    private void toggleSync() {
        // Manual pause removed: syncing stays automatic and auto-pauses immediately on low/no sound or confirmed stop.
    }

    private void finishSession(String message) {
        String finalMessage = message;
        Session previous = session;
        PcmPlayer previousPlayer = pcmPlayer;
        boolean wasStarted = started;
        boolean wasCalibrating = calibrating;
        session = null;
        started = false;
        calibrating = false;
        if (previous != null) {
            previous.captureActive = false;
            stopMic(previous.activeMic);
            PreCapture pre = previous.preCapture;
            if (pre != null) pre.stop();
            if (previous.stream != null) previous.stream.close();
            if (!previous.summaryLogged && (wasStarted || previous.totalChecks > 0 || previous.decoded != null)) {
                previous.summaryLogged = true;
                OnlineService.Track endTrack = previous.discoveredTrack != null
                    ? previous.discoveredTrack
                    : new OnlineService.Track(
                        selectedTitle.isEmpty()
                            ? (previous.trackLabel.isEmpty() ? trackLabel : previous.trackLabel)
                            : selectedTitle,
                        selectedArtist, previous.lockedRecordingKey, null);
                recordHistory(
                    HistoryEntry.EventType.SYNC_ENDED,
                    endTrack,
                    previous.audioSource(),
                    message == null ? "" : message,
                    previous.syncTracker.lastAlignmentConfidence);
                JSONObject summaryEvent = new JSONObject();
                try {
                    summaryEvent.put("event", "session_summary");
                    summaryEvent.put("session_id", previous.sessionId);
                    summaryEvent.put("ended_at_unix_ms", System.currentTimeMillis());
                    summaryEvent.put("preview", versionName);
                    summaryEvent.put("track", previous.trackLabel.isEmpty() ? trackLabel : previous.trackLabel);
                    summaryEvent.put("source", previous.audioSource());
                    summaryEvent.put("session_duration_ms", Math.max(0L, (System.nanoTime() - previous.startedAtNs) / 1_000_000L));
                    if (previous.readyAtNs > previous.startedAtNs) {
                        summaryEvent.put("prepare_ms", (previous.readyAtNs - previous.startedAtNs) / 1_000_000L);
                    }
                    if (previous.firstLockAtNs > previous.startedAtNs) {
                        summaryEvent.put("initial_lock_ms", (previous.firstLockAtNs - previous.startedAtNs) / 1_000_000L);
                    }
                    if (previousPlayer != null) {
                        summaryEvent.put("player_position_ms", previousPlayer.positionMs());
                        summaryEvent.put("output_latency_ms", previousPlayer.outputLatencyMs);
                        summaryEvent.put("output_sample_rate", previousPlayer.outputSampleRate);
                        summaryEvent.put("output_low_latency", previousPlayer.lowLatency);
                        if (!previousPlayer.routedOutputDevice.isEmpty()) {
                            summaryEvent.put("routed_output_device", previousPlayer.routedOutputDevice);
                        }
                        if (previousPlayer.hasCalibratedOffset) {
                            summaryEvent.put("speaker_calibration_ms", previousPlayer.calibratedSpeakerOffsetMs);
                        }
                        summaryEvent.put("speaker_auto_offset_ms", previous.autoSpeakerOffsetMs);
                        summaryEvent.put("speaker_active_offset_ms", previousPlayer.activeSpeakerOffsetMs);
                        summaryEvent.put("speaker_probe_state", previous.speakerProbeState);
                        summaryEvent.put("jump_count", previousPlayer.jumpCount);
                        summaryEvent.put("track_underruns", previousPlayer.underrunCount);
                    }
                    summaryEvent.put("manual_advance_ms", advanceMs);
                    summaryEvent.put("end_reason", message);
                    previous.putSummaryFields(summaryEvent);
                    runOnLogWriter(() -> {
                        try {
                            syncLog.mark(summaryEvent);
                        } catch (IOException ignored) {
                        }
                        ui.post(() -> {
                            if (session == null) exportLog.setEnabled(hasExportableLogs());
                        });
                    });
                } catch (JSONException ignored) {
                }
            }
            recordLyricsDiagEntry(previous, previousPlayer, activeLyrics);
            if (previous.downloadedAudio && previous.discoveredTrack != null
                && previous.totalChecks >= 15
                && previous.matchedChecks <= 2 && previous.noMatchChecks >= 12) {
                final OnlineService.Track badTrack = previous.discoveredTrack;
                if (recentAudioCache != null) {
                    recentAudioCache.removeSong(badTrack.key, badTrack.title, badTrack.artist);
                }
                if (cachedDownloadedTrack != null && badTrack.sameSong(cachedDownloadedTrack)) {
                    clearDownload();
                    cachedDecoded = null;
                    cachedMatcher = null;
                    cachedHasIntroShift = false;
                    cachedIntroShiftMs = 0;
                }
                if (selected != null && "file".equalsIgnoreCase(selected.getScheme())) {
                    String selPath = selected.getPath();
                    if (selPath == null || !new File(selPath).isFile()) {
                        selected = null;
                        selectedRecordingName = NO_RECORDING;
                        selectedTitle = "";
                        selectedArtist = "";
                        selectedAlbum = "";
                        selectedDurationMs = 0;
                        selectedCover = null;
                        showTrackLabel(NO_RECORDING);
                        finalMessage = "Downloaded audio didn’t match playback. Tap Identify & sync to try again.";
                    }
                }
            }
            previous.decoded = null;
        }
        if (previousPlayer != null) {
            previousPlayer.close();
            pcmPlayer = null;
        }
        choose.setEnabled(true);
        listen.setEnabled(selected != null);
        listen.setAction("Listen", Action.PLAY);
        if (progress != null) progress.setEnabled(false);
        if (retryActionButton != null && lastDownloadRetry == null) {
            retryActionButton.setVisibility(View.GONE);
        }
        online.setEnabled(true);
        online.setText("Identify & sync");
        calibrateSpeaker.setEnabled(true);
        refreshCalibrateButton();
        openVideo.setEnabled(true);
        pause.setText("Pause sync");
        pause.setEnabled(false);
        markIssue.setEnabled(false);
        exportLog.setEnabled(hasExportableLogs());
        lastNotifTitle = "";
        lastNotifStatus = "";
        PlaybackKeepAliveService.stopService(this);
        status.setText(finalMessage);
        if (wasCalibrating) showCalibrationStatus(finalMessage);
        updateKeepScreenOn();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ui.removeCallbacks(progressTick);
        ui.post(progressTick);
    }

    @Override
    protected void onStop() {
        // Keep session, audio capture, and playback alive in background via PlaybackKeepAliveService.
        ui.removeCallbacks(progressTick);
        super.onStop();
    }

    private void showAudioModeDialog() {
        AudioEffects.AudioMode[] modes = AudioEffects.AudioMode.values();
        String[] labels = new String[modes.length];
        int selectedIndex = 0;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = modes[i].label;
            if (modes[i] == activeAudioMode) selectedIndex = i;
        }
        new AlertDialog.Builder(this)
            .setTitle("Sound profile")
            .setSingleChoiceItems(labels, selectedIndex, (dialog, which) -> {
                activeAudioMode = modes[which];
                prefs().edit().putString("audio_mode", activeAudioMode.name()).apply();
                if (audioModeButton != null) {
                    audioModeButton.setText("Sound profile: " + activeAudioMode.label);
                }
                PcmPlayer p = pcmPlayer;
                if (p != null) {
                    p.setAudioMode(activeAudioMode);
                    p.calibrationLoaded = false;
                }
                refreshOutputDeviceStatus();
                dialog.dismiss();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showChannelRoutingDialog() {
        ChannelRouting.Mode[] modes = ChannelRouting.Mode.values();
        String[] labels = new String[modes.length];
        int selectedIndex = 0;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = modes[i].label;
            if (modes[i] == activeChannelRouting) selectedIndex = i;
        }
        new AlertDialog.Builder(this)
            .setTitle("Output channels")
            .setSingleChoiceItems(labels, selectedIndex, (dialog, which) -> {
                activeChannelRouting = modes[which];
                prefs().edit().putString("output_channel_mode", activeChannelRouting.name()).apply();
                if (channelModeButton != null) {
                    channelModeButton.setText("Output channels: " + activeChannelRouting.label);
                }
                PcmPlayer p = pcmPlayer;
                if (p != null) p.applyChannelRouting(activeChannelRouting);
                dialog.dismiss();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void recordHistory(
        HistoryEntry.EventType type,
        OnlineService.Track track,
        String source,
        String outcome,
        double confidence
    ) {
        if (historyStore == null) return;
        final HistoryEntry entry = new HistoryEntry(
            System.currentTimeMillis(),
            type,
            track != null ? track.key : "",
            track != null ? track.title : "",
            track != null ? track.artist : "",
            track != null ? track.album : "",
            track != null ? track.releasedYear() : "",
            source,
            outcome,
            confidence
        );
        runOnLogWriter(() -> {
            historyStore.append(entry);
            List<HistoryEntry> reloaded = historyStore.load();
            ui.post(() -> {
                historyEntries = reloaded;
                Runnable hook = onHistoryUpdatedHook;
                if (hook != null) hook.run();
            });
        });
    }

    private void refreshLibraryScreen() {
        if (libraryPlaylistsContainer == null || libraryUploadsContainer == null
            || libraryHistoryContainer == null) {
            return;
        }
        UploadLibrary.Data data = uploadData;
        if (data == null) {
            data = new UploadLibrary.Data(Collections.emptyList(), Collections.emptyList());
        }
        java.util.Map<String, UploadLibrary.UploadedSong> songById = data.songMap();
        renderPlaylistsSection(UploadLibrary.filterPlaylists(data.playlists, songById, librarySearchQuery));
        renderUploadsSection(UploadLibrary.filterSongs(data.songs, librarySearchQuery));
        renderPastSongsSection();
    }

    private void renderPlaylistsSection(List<UploadLibrary.Playlist> playlists) {
        libraryPlaylistsContainer.removeAllViews();
        if (playlists.isEmpty()) {
            libraryPlaylistsContainer.addView(mobile.caption(
                (uploadData == null || uploadData.playlists.isEmpty())
                    ? "Create playlists from your uploaded audio files."
                    : "No playlists match your search.",
                13, MobileUi.MUTED));
            return;
        }
        for (int i = 0; i < playlists.size(); i++) {
            UploadLibrary.Playlist playlist = playlists.get(i);
            if (i > 0) mobile.divider(libraryPlaylistsContainer, 0);
            LinearLayout row = mobile.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(mobile.dp(2), mobile.dp(8), mobile.dp(2), mobile.dp(8));
            row.setBackground(mobile.ripple(Color.TRANSPARENT, Color.TRANSPARENT, 12));
            View badge = mobile.iconTile(Action.PLAYLIST, 44, 10, 0x24ff375f, MobileUi.ACCENT);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(mobile.dp(44), mobile.dp(44));
            badgeLp.setMarginEnd(mobile.dp(12));
            row.addView(badge, badgeLp);
            LinearLayout info = mobile.column();
            TextView title = mobile.caption(playlist.name, 16, Color.WHITE);
            title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            int count = playlist.songIds.size();
            TextView sub = mobile.caption(count == 1 ? "1 uploaded song" : count + " uploaded songs",
                13, MobileUi.MUTED);
            mobile.append(info, title, 0);
            mobile.append(info, sub, 2);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
            TextView arrow = mobile.caption("›", 22, MobileUi.MUTED);
            arrow.setPaddingRelative(mobile.dp(8), 0, mobile.dp(4), 0);
            row.addView(arrow);
            row.setOnClickListener(v -> openPlaylistDialog(playlist.id));
            libraryPlaylistsContainer.addView(row);
        }
    }

    private void renderUploadsSection(List<UploadLibrary.UploadedSong> songs) {
        libraryUploadsContainer.removeAllViews();
        if (songs.isEmpty()) {
            libraryUploadsContainer.addView(mobile.caption(
                (uploadData == null || uploadData.songs.isEmpty())
                    ? "No uploaded songs yet. Tap + Upload audio to add files from your phone."
                    : "No uploaded songs match your search.",
                13, MobileUi.MUTED));
            return;
        }
        for (int i = 0; i < songs.size(); i++) {
            UploadLibrary.UploadedSong song = songs.get(i);
            if (i > 0) mobile.divider(libraryUploadsContainer, 0);
            LinearLayout row = mobile.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(mobile.dp(2), mobile.dp(8), mobile.dp(2), mobile.dp(8));
            row.setBackground(mobile.ripple(Color.TRANSPARENT, Color.TRANSPARENT, 12));
            View badge = mobile.iconTile(Action.MUSIC_NOTE, 44, 10, 0x24ff375f, MobileUi.ACCENT);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(mobile.dp(44), mobile.dp(44));
            badgeLp.setMarginEnd(mobile.dp(12));
            row.addView(badge, badgeLp);
            LinearLayout info = mobile.column();
            TextView title = mobile.caption(song.title, 16, Color.WHITE);
            title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            StringBuilder subText = new StringBuilder();
            if (!song.artist.isEmpty()) subText.append(song.artist);
            if (song.durationMs > 0) {
                if (subText.length() > 0) subText.append(" · ");
                subText.append(clock(song.durationMs));
            }
            mobile.append(info, title, 0);
            if (subText.length() > 0) {
                TextView sub = mobile.caption(subText.toString(), 13, MobileUi.MUTED);
                sub.setMaxLines(1);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                mobile.append(info, sub, 2);
            }
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            Button syncBtn = mobile.button("Sync", true, () -> syncUploadedSong(song));
            syncBtn.setTextSize(12);
            syncBtn.setMinimumHeight(mobile.dp(34));
            syncBtn.setPadding(mobile.dp(14), mobile.dp(4), mobile.dp(14), mobile.dp(4));
            LinearLayout.LayoutParams syncLp = new LinearLayout.LayoutParams(-2, -2);
            syncLp.setMarginStart(mobile.dp(8));
            row.addView(syncBtn, syncLp);

            final MobileUi.ActionButton[] moreHolder = new MobileUi.ActionButton[1];
            moreHolder[0] = mobile.actionButton("Options for " + song.title, Action.ELLIPSIS, 18, false, () -> {
                PopupMenu menu = new PopupMenu(this, moreHolder[0]);
                menu.getMenu().add(0, 1, 0, "Add to playlist");
                menu.getMenu().add(0, 2, 1, "Delete upload");
                menu.setOnMenuItemClickListener(item -> {
                    if (item.getItemId() == 1) promptAddSongToPlaylist(song);
                    else if (item.getItemId() == 2) deleteUploadedSong(song);
                    return true;
                });
                menu.show();
            });
            moreHolder[0].setBackground(mobile.ripple(0x18ffffff, Color.TRANSPARENT, 18));
            LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(mobile.dp(36), mobile.dp(36));
            moreLp.setMarginStart(mobile.dp(6));
            row.addView(moreHolder[0], moreLp);
            row.setOnClickListener(v -> syncUploadedSong(song));
            libraryUploadsContainer.addView(row);
        }
    }

    private void renderPastSongsSection() {
        libraryHistoryContainer.removeAllViews();
        List<HistoryEntry> distinct = HistoryFilter.recentDistinctSongs(historyEntries, 100);
        List<HistoryEntry> shown = HistoryFilter.filter(
            distinct, librarySearchQuery, null, HistoryFilter.SortOrder.NEWEST);
        if (shown.isEmpty()) {
            libraryHistoryContainer.addView(mobile.caption(
                distinct.isEmpty()
                    ? "No past songs yet."
                    : "No past songs match your search.",
                13, MobileUi.MUTED));
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MMM d · HH:mm", Locale.getDefault());
        for (int i = 0; i < shown.size(); i++) {
            HistoryEntry entry = shown.get(i);
            if (i > 0) mobile.divider(libraryHistoryContainer, 0);
            LinearLayout row = mobile.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(mobile.dp(2), mobile.dp(8), mobile.dp(2), mobile.dp(8));
            row.setBackground(mobile.ripple(Color.TRANSPARENT, Color.TRANSPARENT, 12));
            View badge = mobile.iconTile(Action.IDENTIFY, 44, 10, 0x18ffffff, 0xd8ffffff);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(mobile.dp(44), mobile.dp(44));
            badgeLp.setMarginEnd(mobile.dp(12));
            row.addView(badge, badgeLp);
            LinearLayout info = mobile.column();
            TextView head = mobile.caption(
                entry.title.isEmpty() ? entry.displayTitle() : entry.title,
                16,
                Color.WHITE);
            head.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            head.setMaxLines(1);
            head.setEllipsize(TextUtils.TruncateAt.END);
            mobile.append(info, head, 0);
            StringBuilder meta = new StringBuilder();
            if (!entry.artist.isEmpty()) meta.append(entry.artist).append(" · ");
            meta.append(fmt.format(new Date(entry.timestampMs)));
            TextView sub = mobile.caption(meta.toString(), 13, MobileUi.MUTED);
            sub.setMaxLines(1);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            mobile.append(info, sub, 2);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
            TextView arrow = mobile.caption("›", 22, MobileUi.MUTED);
            arrow.setPaddingRelative(mobile.dp(8), 0, mobile.dp(4), 0);
            row.addView(arrow);
            row.setOnClickListener(v -> showHistoryEntryDetails(entry));
            libraryHistoryContainer.addView(row);
        }
    }

    private void syncUploadedSong(UploadLibrary.UploadedSong song) {
        if (song == null || uploadLibrary == null) return;
        File file = uploadLibrary.audioFile(song);
        if (file == null || !file.isFile() || file.length() <= 0L) {
            status.setText("Uploaded audio file is missing.");
            deleteUploadedSong(song);
            return;
        }
        loadUploadedIntoPlayer(song, file, true);
    }

    private void loadUploadedIntoPlayer(UploadLibrary.UploadedSong song, File file, boolean autoStart) {
        audioImportGeneration++;
        if (session != null) finishSession("Switching song…");
        clearDownload();
        OnlineService.Track localTrack = new OnlineService.Track(
            song.title, song.artist, "", null, "", null, song.album, "");
        foundTrack = localTrack;
        showTrack(localTrack);
        showRecording(Uri.fromFile(file), song.displayTitle());
        selectedTitle = song.title;
        selectedArtist = song.artist;
        selectedAlbum = song.album;
        selectedDurationMs = song.durationMs;
        status.setText(autoStart
            ? "Starting sync…"
            : "Uploaded to Library · play nearby and tap Listen.");
        progress.setProgress(0);
        resetDisplayedTime();
        listen.setEnabled(true);
        mobile.show(Tab.PLAYER);
        fetchLyricsAsync(
            "upload:" + song.id + ":" + song.title,
            song.title, song.artist, song.album,
            song.durationMs > 0 ? Math.round(song.durationMs / 1000.0f) : 0, "");
        if (autoStart) startWithMic(false);
    }

    private void deleteUploadedSong(UploadLibrary.UploadedSong song) {
        if (song == null || uploadLibrary == null) return;
        runOnLogWriter(() -> {
            UploadLibrary.Data next = uploadLibrary.removeUpload(song.id);
            ui.post(() -> {
                uploadData = next;
                refreshLibraryScreen();
            });
        });
    }

    private void promptCreatePlaylist() {
        promptCreatePlaylistAndOptionallyAdd(null);
    }

    private void promptCreatePlaylistAndOptionallyAdd(UploadLibrary.UploadedSong songToAdd) {
        MobileUi.TextField nameField = mobile.textField(false, "Playlist name", MobileUi.CONTROL);
        LinearLayout container = mobile.column();
        container.setPadding(mobile.dp(20), mobile.dp(12), mobile.dp(20), mobile.dp(4));
        container.addView(nameField.box, new LinearLayout.LayoutParams(-1, -2));
        new AlertDialog.Builder(this)
            .setTitle("New playlist")
            .setView(container)
            .setPositiveButton("Create", (d, w) -> {
                String name = nameField.input.getText() == null
                    ? "" : nameField.input.getText().toString().trim();
                if (name.isEmpty() || uploadLibrary == null) return;
                runOnLogWriter(() -> {
                    UploadLibrary.Playlist created = uploadLibrary.createPlaylist(name);
                    if (created != null && songToAdd != null) {
                        uploadLibrary.addSongToPlaylist(created.id, songToAdd.id);
                    }
                    UploadLibrary.Data next = uploadLibrary.load();
                    ui.post(() -> {
                        uploadData = next;
                        refreshLibraryScreen();
                    });
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void promptAddSongToPlaylist(UploadLibrary.UploadedSong song) {
        if (song == null || uploadData == null) return;
        List<UploadLibrary.Playlist> playlists = uploadData.playlists;
        if (playlists.isEmpty()) {
            promptCreatePlaylistAndOptionallyAdd(song);
            return;
        }
        String[] labels = new String[playlists.size() + 1];
        for (int i = 0; i < playlists.size(); i++) {
            labels[i] = playlists.get(i).name + " (" + playlists.get(i).songIds.size() + ")";
        }
        labels[playlists.size()] = "+ Create new playlist";
        new AlertDialog.Builder(this)
            .setTitle("Add “" + song.title + "” to playlist")
            .setItems(labels, (d, which) -> {
                if (which == playlists.size()) {
                    promptCreatePlaylistAndOptionallyAdd(song);
                } else {
                    String pid = playlists.get(which).id;
                    runOnLogWriter(() -> {
                        UploadLibrary.Data next = uploadLibrary.addSongToPlaylist(pid, song.id);
                        ui.post(() -> {
                            uploadData = next;
                            refreshLibraryScreen();
                        });
                    });
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void openPlaylistDialog(String playlistId) {
        if (isFinishing() || isDestroyed()) return;
        if (playlistId == null || uploadLibrary == null || uploadData == null) return;
        UploadLibrary.Data data = uploadData;
        UploadLibrary.Playlist found = null;
        for (UploadLibrary.Playlist p : data.playlists) {
            if (p.id.equals(playlistId)) {
                found = p;
                break;
            }
        }
        if (found == null) return;
        final UploadLibrary.Playlist playlist = found;
        java.util.Map<String, UploadLibrary.UploadedSong> songById = data.songMap();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(MobileUi.BACKGROUND);
        root.setPadding(mobile.dp(18), mobile.dp(12), mobile.dp(18), mobile.dp(8));

        ScrollView scroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(mobile.dp(320), MeasureSpec.AT_MOST));
            }
        };
        LinearLayout rows = mobile.column();
        scroll.addView(rows);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        final AlertDialog[] holder = new AlertDialog[1];
        if (playlist.songIds.isEmpty()) {
            mobile.append(rows, mobile.caption(
                "This playlist has no uploaded songs yet. Tap Add song below.",
                14, MobileUi.MUTED), 8);
        } else {
            for (String sid : playlist.songIds) {
                UploadLibrary.UploadedSong song = songById.get(sid);
                if (song == null) continue;
                LinearLayout row = mobile.row();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, mobile.dp(6), 0, mobile.dp(6));
                TextView label = mobile.caption(song.displayTitle(), 14, Color.WHITE);
                label.setMaxLines(1);
                label.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));

                Button playBtn = mobile.button("Sync", true, () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    syncUploadedSong(song);
                });
                Button rmBtn = mobile.button("×", false, () -> {
                    runOnLogWriter(() -> {
                        UploadLibrary.Data next = uploadLibrary.removeSongFromPlaylist(playlist.id, song.id);
                        ui.post(() -> {
                            uploadData = next;
                            refreshLibraryScreen();
                            if (holder[0] != null) holder[0].dismiss();
                            openPlaylistDialog(playlist.id);
                        });
                    });
                });
                for (Button b : new Button[] {playBtn, rmBtn}) {
                    b.setTextSize(12);
                    b.setMinimumHeight(mobile.dp(34));
                    b.setPadding(mobile.dp(10), mobile.dp(4), mobile.dp(10), mobile.dp(4));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                    lp.setMarginStart(mobile.dp(6));
                    row.addView(b, lp);
                }
                rows.addView(row);
            }
        }

        holder[0] = new AlertDialog.Builder(this)
            .setTitle(playlist.name)
            .setView(root)
            .setPositiveButton("Close", null)
            .setNeutralButton("+ Add song", (d, w) -> promptPickSongForPlaylist(playlist))
            .setNegativeButton("Delete list", (d, w) -> new AlertDialog.Builder(this)
                .setTitle("Delete playlist “" + playlist.name + "”?")
                .setMessage("Uploaded audio files will remain in your Uploaded songs list.")
                .setPositiveButton("Delete", (d2, w2) -> runOnLogWriter(() -> {
                    UploadLibrary.Data next = uploadLibrary.deletePlaylist(playlist.id);
                    ui.post(() -> {
                        uploadData = next;
                        refreshLibraryScreen();
                    });
                }))
                .setNegativeButton("Cancel", null)
                .show())
            .show();
    }

    private void promptPickSongForPlaylist(UploadLibrary.Playlist playlist) {
        if (playlist == null || uploadData == null) return;
        List<UploadLibrary.UploadedSong> all = uploadData.songs;
        List<UploadLibrary.UploadedSong> available = new ArrayList<>();
        for (UploadLibrary.UploadedSong s : all) {
            if (!playlist.songIds.contains(s.id)) available.add(s);
        }
        if (available.isEmpty()) {
            new AlertDialog.Builder(this)
                .setTitle(playlist.name)
                .setMessage(all.isEmpty()
                    ? "Upload an audio file first using + Upload audio."
                    : "All uploaded songs are already in this playlist.")
                .setPositiveButton("Upload audio", (d, w) -> pickAudio())
                .setNegativeButton("Close", null)
                .show();
            return;
        }
        String[] labels = new String[available.size()];
        for (int i = 0; i < available.size(); i++) {
            labels[i] = available.get(i).displayTitle();
        }
        new AlertDialog.Builder(this)
            .setTitle("Add song to “" + playlist.name + "”")
            .setItems(labels, (d, which) -> {
                String sid = available.get(which).id;
                runOnLogWriter(() -> {
                    UploadLibrary.Data next = uploadLibrary.addSongToPlaylist(playlist.id, sid);
                    ui.post(() -> {
                        uploadData = next;
                        refreshLibraryScreen();
                        openPlaylistDialog(playlist.id);
                    });
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void confirmClearHistory() {
        new AlertDialog.Builder(this)
            .setTitle("Clear past songs?")
            .setMessage("This removes all saved recognition and playback history on this device.")
            .setPositiveButton("Clear", (d, w) -> {
                if (historyStore == null) return;
                runOnLogWriter(() -> {
                    historyStore.clear();
                    ui.post(() -> {
                        historyEntries = new ArrayList<>();
                        refreshLibraryScreen();
                        status.setText("Past songs cleared.");
                    });
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showHistoryEntryDetails(HistoryEntry entry) {
        if (entry == null) return;
        SimpleDateFormat fmt = new SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.getDefault());
        StringBuilder msg = new StringBuilder();
        if (!entry.artist.isEmpty()) msg.append("Artist: ").append(entry.artist).append('\n');
        if (!entry.album.isEmpty()) msg.append("Album: ").append(entry.album).append('\n');
        if (!entry.released.isEmpty()) msg.append("Year: ").append(entry.released).append('\n');
        msg.append("Last played: ").append(fmt.format(new Date(entry.timestampMs)));
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(entry.title.isEmpty() ? entry.displayTitle() : entry.title)
            .setMessage(msg.toString().trim())
            .setNegativeButton("Close", null);
        if (!entry.title.isEmpty()) {
            b.setPositiveButton("Sync again", (d, w) -> syncSearchedTrack(
                new OnlineService.Track(entry.title, entry.artist, entry.recordingKey, null, "", null, entry.album, entry.released),
                0));
        }
        b.show();
    }

    private static void deleteLegacyLibraryDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    deleteLegacyLibraryDir(child);
                } else {
                    child.delete();
                }
            }
        }
        dir.delete();
    }

    private static void cleanupStaleTempAudio(File cacheDir) {
        if (cacheDir == null || !cacheDir.isDirectory()) return;
        File[] files = cacheDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.getName().startsWith("song-sync-") && f.getName().endsWith(".audio")) {
                f.delete();
            }
        }
    }

    private void setCacheRecentSongs(boolean enabled) {
        if (cacheRecentSongsEnabled == enabled) return;
        cacheRecentSongsEnabled = enabled;
        prefs().edit().putBoolean("cache_recent_songs_enabled", cacheRecentSongsEnabled).apply();
        if (cacheRecentSongsButton != null && cacheRecentSongsButton.isChecked() != cacheRecentSongsEnabled) {
            cacheRecentSongsButton.setChecked(cacheRecentSongsEnabled);
        }
        if (!cacheRecentSongsEnabled) {
            if (cachedDownloadedTrack != null) {
                cachedDownloadedFile = null;
                cachedDownloadedTrack = null;
                cachedDecoded = null;
                cachedMatcher = null;
            }
            if (recentAudioCache != null) {
                runOnLogWriter(recentAudioCache::clear);
            }
        }
    }

    private void setHqMode(boolean enabled) {
        if (hqModeEnabled == enabled) return;
        hqModeEnabled = enabled;
        prefs().edit().putBoolean("hq_mode_enabled", hqModeEnabled).apply();
        if (hqModeButton != null && hqModeButton.isChecked() != hqModeEnabled) {
            hqModeButton.setChecked(hqModeEnabled);
        }
        Session active = session;
        if (hqModeEnabled && active != null && started && !active.hqUpgraded) {
            startHqUpgrade(active);
        }
    }

    private void setCleanMode(boolean enabled) {
        if (cleanModeEnabled == enabled) return;
        cleanModeEnabled = enabled;
        prefs().edit().putBoolean("clean_mode_enabled", cleanModeEnabled).apply();
        if (cleanModeButton != null && cleanModeButton.isChecked() != cleanModeEnabled) {
            cleanModeButton.setChecked(cleanModeEnabled);
        }
        if (songSearch != null) {
            songSearch.refreshIfActive();
        }
        if (cleanModeEnabled && activeLyrics != null) {
            activeLyrics = LyricsService.censorLyrics(activeLyrics);
            displayedLyrics = null;
            plainLyrics = null;
            renderLyricsNow();
        }
    }

    private void setFastMode(boolean enabled) {
        if (fastModeEnabled == enabled) return;
        fastModeEnabled = enabled;
        prefs().edit().putBoolean("fast_mode_enabled", fastModeEnabled).apply();
        if (fastModeHomeButton != null && fastModeHomeButton.isChecked() != fastModeEnabled) {
            fastModeHomeButton.setChecked(fastModeEnabled);
        }
        if (fastModeSettingsButton != null && fastModeSettingsButton.isChecked() != fastModeEnabled) {
            fastModeSettingsButton.setChecked(fastModeEnabled);
        }
        if (fastModeEnabled) {
            EmbeddedDownloader.warmUp(getApplicationContext());
        }
        Session active = session;
        if (active != null) {
            active.fastMode = fastModeEnabled;
            PreCapture pre = active.preCapture;
            if (pre != null) pre.window.wake();
        }
    }

    private void resetDeviceCalibration() {
        new AlertDialog.Builder(this)
            .setTitle("Reset device calibration?")
            .setMessage("This removes saved speaker and headphone timing calibrations. You can re-calibrate anytime.")
            .setPositiveButton("Reset", (dialog, which) -> {
                deviceCalibration.resetAll();
                clearSpeakerCalibration();
                android.content.SharedPreferences.Editor ed = prefs().edit()
                    .remove("device_cal_profiles_v1")
                    .remove("device_cal_profiles_v2");
                for (String key : prefs().getAll().keySet()) {
                    if (key.startsWith("route_advance_ms:")) ed.remove(key);
                }
                ed.apply();
                applyAdvanceUi(0);
                PcmPlayer p = pcmPlayer;
                if (p != null) p.calibrationLoaded = false;
                refreshOutputDeviceStatus();
                status.setText("Device calibration reset.");
                showCalibrationStatus(status.getText());
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void registerOutputRouteListener() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;
        deviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                handleAudioDevicesChanged();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                handleAudioDevicesChanged();
            }
        };
        am.registerAudioDeviceCallback(deviceCallback, ui);
    }

    private void handleAudioDevicesChanged() {
        PcmPlayer p = pcmPlayer;
        if (p != null) p.calibrationLoaded = false;
        refreshOutputDeviceStatus();
    }

    private void refreshOutputDeviceStatus() {
        if (outputDeviceStatus == null) return;
        String label = activeOutputRouteLabel;
        if (label.isEmpty()) {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                for (AudioDeviceInfo d : devs) {
                    String mapped = routedDeviceLabel(d);
                    if (!SpeakerSync.isBuiltInSpeakerLabel(mapped)) {
                        label = mapped;
                        break;
                    }
                }
                if (label.isEmpty() && devs.length > 0) {
                    label = routedDeviceLabel(devs[0]);
                }
            }
        }
        DeviceCalibration.OutputDeviceType type = DeviceCalibration.OutputDeviceType.fromRouteLabel(label);
        PcmPlayer p = pcmPlayer;
        int rate = p != null ? p.outputSampleRate : 48000;
        boolean lowLat = p != null && p.lowLatency;
        DeviceCalibration.Profile prof = deviceCalibration.getOrCreate(
            label, rate, lowLat, activeAudioMode.label);
        String calText;
        if (devMode) {
            if (prof.isUsable()) {
                calText = String.format(Locale.ROOT, " (%+d ms · %.0f%%)", prof.activeOffsetMs(), prof.confidence * 100.0);
            } else if (prof.effectiveOffsetMs() != 0) {
                calText = String.format(Locale.ROOT, " (%+d ms default)", prof.effectiveOffsetMs());
            } else {
                calText = " (uncalibrated)";
            }
        } else {
            calText = prof.isUsable() ? " (calibrated)" : "";
        }
        outputDeviceStatus.setText("Output: " + type.displayName + calText);
    }

    @Override
    protected void onDestroy() {
        if (playerMenuPopup != null && playerMenuPopup.isShowing()) {
            try {
                playerMenuPopup.dismiss();
            } catch (IllegalArgumentException ignored) {
            }
        }
        playerMenuPopup = null;
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null && deviceCallback != null) {
            try {
                am.unregisterAudioDeviceCallback(deviceCallback);
            } catch (RuntimeException ignored) {
            }
        }
        PlaybackKeepAliveService.clearStopCallback(notificationStop);
        if (session != null) {
            finishSession("Listening stopped when the app was closed.");
        } else {
            PlaybackKeepAliveService.stopService(this);
        }
        // Keep posted download cleanup callbacks, which discard results of cancelled sessions.
        ui.removeCallbacks(progressTick);
        songSearch.destroy();
        resetLoadedLyrics();
        clearDownload();
        logWriter.shutdown();
        super.onDestroy();
    }
}
