package org.songsync.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class OnlineService {
    private static final int RESPONSE_LIMIT = 512 * 1024;
    private static final int AUDIO_LIMIT = 48 * 1024 * 1024;
    private static final int ARTWORK_LIMIT = 2 * 1024 * 1024;
    private static final Pattern WATCH_ID = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{11})(?:&|$)");
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern MZSTATIC_SIZE = Pattern.compile("^(.*)/(\\d+)x(\\d+)([^/]*)$");

    static final class Track {
        final String title;
        final String artist;
        final String key;
        final String video;
        final String fallbackLyrics;
        final URI artwork;
        final String album;
        final String released;
        final boolean explicit;

        Track(String title, String artist, String key, String video) {
            this(title, artist, key, video, "", null, "", "", false);
        }

        Track(String title, String artist, String key, String video, String fallbackLyrics) {
            this(title, artist, key, video, fallbackLyrics, null, "", "", false);
        }

        Track(String title, String artist, String key, String video, String fallbackLyrics, URI artwork) {
            this(title, artist, key, video, fallbackLyrics, artwork, "", "", false);
        }

        Track(
            String title,
            String artist,
            String key,
            String video,
            String fallbackLyrics,
            URI artwork,
            String album,
            String released
        ) {
            this(title, artist, key, video, fallbackLyrics, artwork, album, released, false);
        }

        Track(
            String title,
            String artist,
            String key,
            String video,
            String fallbackLyrics,
            URI artwork,
            String album,
            String released,
            boolean explicit
        ) {
            this.title = title;
            this.artist = artist;
            this.key = key;
            this.video = video;
            this.fallbackLyrics = fallbackLyrics == null ? "" : fallbackLyrics;
            this.artwork = artwork;
            this.album = album == null ? "" : album.trim();
            this.released = released == null ? "" : released.trim();
            this.explicit = explicit;
        }

        Track withVideo(String link) {
            return new Track(title, artist, key, link, fallbackLyrics, artwork, album, released, explicit);
        }

        String displayName() {
            return artist.isEmpty() ? title : title + " · " + artist;
        }

        String releasedYear() {
            if (released.isEmpty()) return "";
            java.util.regex.Matcher ym = Pattern.compile("\\b((?:19|20)\\d{2})\\b").matcher(released);
            return ym.find() ? ym.group(1) : released;
        }

        String albumAndYear() {
            String yr = releasedYear();
            if (!album.isEmpty() && !yr.isEmpty() && !album.contains(yr)) {
                return album + " · " + yr;
            }
            return !album.isEmpty() ? album : yr;
        }

        boolean sameSong(Track other) {
            if (other == null) return false;
            if (!key.isEmpty() && !other.key.isEmpty()) return key.equals(other.key);
            return title.equalsIgnoreCase(other.title) && artist.equalsIgnoreCase(other.artist);
        }
    }

    static final class Recognition {
        final Track track;
        final int matchCount;
        final double timeSkew;
        final double freqSkew;
        final boolean confident;
        final double offsetSeconds;

        Recognition(Track track, int matchCount, double timeSkew, double freqSkew, boolean confident) {
            this(track, matchCount, timeSkew, freqSkew, confident, Double.NaN);
        }

        Recognition(
            Track track,
            int matchCount,
            double timeSkew,
            double freqSkew,
            boolean confident,
            double offsetSeconds
        ) {
            this.track = track;
            this.matchCount = matchCount;
            this.timeSkew = timeSkew;
            this.freqSkew = freqSkew;
            this.confident = confident;
            this.offsetSeconds = offsetSeconds;
        }
    }

    private static final Pattern UNOFFICIAL_MIX_RE = Pattern.compile(
        "\\b(?:mix|mashup|jukebox|nonstop|non-stop|megamix|production|productions|dj)\\b",
        Pattern.CASE_INSENSITIVE);

    static boolean isLikelyUnofficialMix(String title, String artist, String album, String released) {
        boolean missingMeta = (album == null || album.trim().isEmpty())
            && (released == null || released.trim().isEmpty());
        if (!missingMeta) return false;
        String combined = ((title == null ? "" : title) + " " + (artist == null ? "" : artist)).trim();
        return !combined.isEmpty() && UNOFFICIAL_MIX_RE.matcher(combined).find();
    }

    static boolean isConfidentMatch(int sampleMs, int matchCount, double timeSkew, double freqSkew) {
        if (matchCount < 1 || !Double.isFinite(timeSkew) || !Double.isFinite(freqSkew)) return false;
        if (sampleMs < 3500 && matchCount == 1 && timeSkew == 0.0 && freqSkew == 0.0) return false;
        if (sampleMs < 4000) {
            return Math.abs(timeSkew) <= 0.010 && Math.abs(freqSkew) <= 0.010;
        }
        return Math.abs(timeSkew) <= 0.025 && Math.abs(freqSkew) <= 0.025;
    }

    static Track recognize(short[] samples, BooleanSupplier active) throws IOException {
        Recognition recognition = recognizeDetails(samples, active);
        return recognition == null ? null : recognition.track;
    }

    static Recognition recognizeDetails(short[] samples, BooleanSupplier active) throws IOException {
        return recognizeDetails(samples, active, Long.MAX_VALUE);
    }

    static Recognition recognizeDetails(short[] samples, BooleanSupplier active, long deadlineNs) throws IOException {
        String fingerprint = OnlineFingerprint.encode(samples);
        if (fingerprint == null || !active.getAsBoolean()) return null;
        try {
            int sampleMs = samples.length * 1000 / OnlineFingerprint.RATE;
            JSONObject signature = new JSONObject().put("uri", fingerprint)
                .put("samplems", sampleMs);
            String tz = TimeZone.getDefault().getID();
            JSONObject payload = new JSONObject().put("signature", signature)
                .put("timestamp", System.currentTimeMillis())
                .put("timezone", tz == null || tz.isEmpty() ? "UTC" : tz)
                .put("context", new JSONObject()).put("geolocation", new JSONObject());
            JSONObject answer = tag(payload, deadlineNs);
            if (!active.getAsBoolean()) return null;
            JSONObject track = answer.optJSONObject("track");
            if (track == null) return null;
            String title = track.optString("title").trim();
            String artist = track.optString("subtitle").trim();
            if (title.isEmpty()) return null;
            JSONArray matches = answer.optJSONArray("matches");
            int matchCount = matches == null ? 0 : matches.length();
            double timeSkew = 0.0;
            double freqSkew = 0.0;
            double offsetSeconds = Double.NaN;
            if (matches != null && matches.length() > 0) {
                JSONObject first = matches.optJSONObject(0);
                if (first != null) {
                    timeSkew = first.optDouble("timeskew", 0.0);
                    freqSkew = first.optDouble("frequencyskew", 0.0);
                    offsetSeconds = first.optDouble("offset", Double.NaN);
                }
            }
            JSONObject images = track.optJSONObject("images");
            String rawArtwork = images == null ? "" : images.optString("coverarthq");
            if (rawArtwork.isEmpty() && images != null) rawArtwork = images.optString("coverart");
            URI artwork = rawArtwork.isEmpty() ? null : artworkUri(rawArtwork);
            JSONObject hub = track.optJSONObject("hub");
            boolean explicit = track.optBoolean("explicit", false)
                || (hub != null && hub.optBoolean("explicit", false));
            Track parsed = new Track(
                title, artist, track.optString("key"), extractDirectVideo(track),
                extractFallbackLyrics(track), artwork,
                extractMetadataValue(track, "Album"), extractMetadataValue(track, "Released"),
                explicit);
            boolean confident = isConfidentMatch(sampleMs, matchCount, timeSkew, freqSkew)
                && !(sampleMs < 7500 && isLikelyUnofficialMix(title, artist, parsed.album, parsed.released));
            return new Recognition(parsed, matchCount, timeSkew, freqSkew, confident, offsetSeconds);
        } catch (JSONException error) {
            throw new IOException("Online lookup returned an unexpected response.", error);
        }
    }

    private static String deviceCountry() {
        String country = Locale.getDefault().getCountry();
        if (country != null) {
            String upper = country.trim().toUpperCase(Locale.ROOT);
            if (upper.matches("[A-Z]{2}")) return upper;
        }
        return "US";
    }

    static String extractDirectVideo(JSONObject track) {
        JSONArray sections = track.optJSONArray("sections");
        if (sections == null) return null;
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            if (section == null || !"VIDEO".equals(section.optString("type"))) continue;
            JSONObject youtubeUrl = section.optJSONObject("youtubeurl");
            if (youtubeUrl == null) continue;
            JSONArray actions = youtubeUrl.optJSONArray("actions");
            if (actions == null) continue;
            for (int j = 0; j < actions.length(); j++) {
                JSONObject action = actions.optJSONObject(j);
                if (action == null) continue;
                String video = canonicalVideo(action.optString("uri"));
                if (video != null) return video;
            }
        }
        return null;
    }

    static String extractMetadataValue(JSONObject track, String metadataTitle) {
        if (track == null || metadataTitle == null) return "";
        JSONArray sections = track.optJSONArray("sections");
        if (sections == null) return "";
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            if (section == null || !"SONG".equals(section.optString("type"))) continue;
            JSONArray meta = section.optJSONArray("metadata");
            if (meta == null) continue;
            for (int j = 0; j < meta.length(); j++) {
                JSONObject item = meta.optJSONObject(j);
                if (item != null && metadataTitle.equalsIgnoreCase(item.optString("title").trim())) {
                    String text = item.optString("text", "").trim();
                    if (!text.isEmpty()) return text;
                }
            }
        }
        return "";
    }

    static String extractFallbackLyrics(JSONObject track) {
        JSONArray sections = track.optJSONArray("sections");
        if (sections == null) return "";
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            if (section == null || !"LYRICS".equals(section.optString("type"))) continue;
            JSONArray lines = section.optJSONArray("text");
            if (lines == null || lines.length() == 0) continue;
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < lines.length(); j++) {
                if (j > 0) sb.append('\n');
                sb.append(lines.optString(j, ""));
            }
            String joined = sb.toString().trim();
            if (!joined.isEmpty()) return joined;
        }
        return "";
    }

    // Discovery request format follows the MIT ShazamIO client. No credential is required.
    private static JSONObject tag(JSONObject payload, long deadlineNs) throws IOException, JSONException {
        String id = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        String requestId = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        String endpoint = "https://amp.shazam.com/discovery/v5/en-US/" + deviceCountry()
            + "/iphone/-/tag/" + id + "/" + requestId
            + "?sync=true&webv3=true&sampling=true&connected="
            + "&shazamapiversion=v3&sharehub=true&hubv5minorversion=v5.1&hidelb=true&video=v3";
        HttpURLConnection connection = connect(URI.create(endpoint));
        try {
            if (deadlineNs != Long.MAX_VALUE) {
                int remainingMs = (int) ((deadlineNs - System.nanoTime()) / 1_000_000L);
                if (remainingMs <= 0) throw new java.net.SocketTimeoutException("Recognition deadline elapsed.");
                connection.setConnectTimeout(Math.min(3000, Math.max(1, remainingMs / 2)));
                connection.setReadTimeout(Math.min(4000, Math.max(1, remainingMs / 2)));
            }
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("X-Shazam-Platform", "IPHONE");
            connection.setRequestProperty("X-Shazam-AppVersion", "14.1.0");
            connection.setRequestProperty("Accept-Language", "en-US");
            connection.setDoOutput(true);
            byte[] data = payload.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(data.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(data);
            }
            return readJson(connection);
        } finally {
            connection.disconnect();
        }
    }

    static String lookUpVideo(String title, String artist, String key) {
        if (artist.isEmpty()) return null;
        String id = key.matches("[0-9]{1,20}") ? key : "1";
        try {
            String query = URLEncoder.encode(artist + " " + title, "UTF-8");
            URI endpoint = URI.create("https://cdn.shazam.com/video/v3/-/" + deviceCountry()
                + "/iphone/" + id + "/youtube/video?q=" + query);
            HttpURLConnection connection = connect(endpoint);
            connection.setConnectTimeout(7000);
            connection.setReadTimeout(8000);
            try {
                JSONArray actions = readJson(connection).optJSONArray("actions");
                if (actions == null) return null;
                for (int i = 0; i < actions.length(); i++) {
                    JSONObject action = actions.optJSONObject(i);
                    if (action != null && "video:youtube".equals(action.optString("name"))) {
                        String video = canonicalVideo(action.optString("uri"));
                        if (video != null) return video;
                    }
                }
            } finally {
                connection.disconnect();
            }
        } catch (IOException | JSONException | IllegalArgumentException ignored) {
            // The identified song can still open a browser search.
        }
        return null;
    }

    static String canonicalVideo(String raw) {
        try {
            URI parsed = URI.create(raw);
            if (!"https".equalsIgnoreCase(parsed.getScheme()) || parsed.getUserInfo() != null) {
                return null;
            }
            String host = parsed.getHost();
            String path = parsed.getPath();
            String video = null;
            if ("youtu.be".equalsIgnoreCase(host) && path != null && path.startsWith("/")) {
                video = path.substring(1);
            } else if ("/watch".equals(path) && ("www.youtube.com".equalsIgnoreCase(host)
                || "youtube.com".equalsIgnoreCase(host) || "m.youtube.com".equalsIgnoreCase(host))) {
                Matcher matcher = WATCH_ID.matcher(parsed.getRawQuery() == null ? "" : parsed.getRawQuery());
                if (matcher.find()) video = matcher.group(1);
            }
            return video != null && VIDEO_ID.matcher(video).matches()
                ? "https://www.youtube.com/watch?v=" + video : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static URI audioUri(String raw) {
        URI uri = URI.create(raw.trim());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
            || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Enter a direct HTTPS link to an audio file.");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("youtu.be") || host.equals("youtube.com") || host.endsWith(".youtube.com")) {
            throw new IllegalArgumentException("Use a direct audio file link. Open YouTube is for video links.");
        }
        return uri;
    }

    static void download(URI uri, File target, BooleanSupplier active) throws IOException {
        for (int redirect = 0; redirect <= 4 && active.getAsBoolean(); redirect++) {
            HttpURLConnection connection = connect(uri);
            try {
                int code = connection.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new IOException("The audio server sent an invalid redirect.");
                    uri = audioUri(uri.resolve(location).toString());
                    continue;
                }
                requireSuccess(code);
                saveAudio(connection, target, active);
                return;
            } finally {
                connection.disconnect();
            }
        }
        if (active.getAsBoolean()) throw new IOException("The audio link redirected too many times.");
    }

    static void saveAudio(HttpURLConnection connection, File target, BooleanSupplier active)
        throws IOException {
        String type = connection.getContentType();
        if (type != null && !isAudio(type)) {
            throw new IOException("The link returned a webpage or unsupported file. Use a direct audio URL.");
        }
        if (connection.getContentLengthLong() > AUDIO_LIMIT) {
            throw new IOException("The audio file exceeds 48 MB.");
        }
        try (InputStream input = connection.getInputStream();
             OutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[16384];
            int total = 0;
            int size;
            while (active.getAsBoolean() && (size = input.read(buffer)) != -1) {
                total += size;
                if (total > AUDIO_LIMIT) throw new IOException("The audio file exceeds 48 MB.");
                output.write(buffer, 0, size);
            }
            if (total == 0 && active.getAsBoolean()) throw new IOException("The audio file is empty.");
        }
    }

    private static boolean isAudio(String type) {
        String normalized = type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return normalized.startsWith("audio/") || normalized.equals("application/octet-stream")
            || normalized.equals("application/ogg") || normalized.equals("video/mp4")
            || normalized.equals("application/mp4");
    }

    private static URI artworkUri(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            URI uri = URI.create(value.trim());
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                || !host.toLowerCase(Locale.ROOT).endsWith(".mzstatic.com")
                || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
            String rawPath = uri.getRawPath();
            if (rawPath != null) {
                Matcher m = MZSTATIC_SIZE.matcher(rawPath);
                if (m.matches()) {
                    try {
                        int w = Integer.parseInt(m.group(2));
                        int h = Integer.parseInt(m.group(3));
                        if (Math.min(w, h) > 0 && Math.min(w, h) < 800) {
                            String upgradedPath = m.group(1) + "/1000x1000" + m.group(4);
                            String portPart = uri.getPort() > 0 ? ":" + uri.getPort() : "";
                            String queryPart = uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "";
                            return URI.create(uri.getScheme() + "://" + host + portPart + upgradedPath + queryPart);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            return uri;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static byte[] loadArtwork(URI uri) throws IOException {
        HttpURLConnection connection = connect(uri);
        try {
            requireSuccess(connection.getResponseCode());
            String type = connection.getContentType();
            if (type == null || !type.startsWith("image/")) return null;
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (result.size() + count > ARTWORK_LIMIT) return null;
                    result.write(buffer, 0, count);
                }
            }
            return result.toByteArray();
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection connect(URI uri) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(6000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "song-sync/0.15");
        return connection;
    }

    private static JSONObject readJson(HttpURLConnection connection) throws IOException, JSONException {
        requireSuccess(connection.getResponseCode());
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (InputStream input = connection.getInputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (result.size() + count > RESPONSE_LIMIT) throw new IOException("Online response was too large.");
                result.write(buffer, 0, count);
            }
        }
        return new JSONObject(result.toString("UTF-8"));
    }

    private static void requireSuccess(int code) throws IOException {
        if (code != HttpURLConnection.HTTP_OK) throw new IOException("The server returned HTTP " + code + ".");
    }

    static final class SearchResult {
        final Track track;
        final String album;
        final int durationMs;

        SearchResult(Track track, String album, int durationMs) {
            this.track = track;
            this.album = album == null ? "" : album.trim();
            this.durationMs = Math.max(0, durationMs);
        }
    }

    static List<SearchResult> searchTracks(String query) throws IOException {
        return searchTracks(query, false);
    }

    static List<SearchResult> searchTracks(String query, boolean cleanMode) throws IOException {
        if (query == null || query.trim().isEmpty()) return new ArrayList<>();
        String url = "https://itunes.apple.com/search?media=music&entity=song&limit=12&term="
            + URLEncoder.encode(query.trim(), "UTF-8");
        if (cleanMode) {
            url += "&explicit=No";
        }
        URI uri = URI.create(url);
        HttpURLConnection connection = connect(uri);
        try {
            JSONObject root = readJson(connection);
            JSONArray results = root.optJSONArray("results");
            List<SearchResult> out = new ArrayList<>();
            if (results == null) return out;
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.optJSONObject(i);
                if (item == null) continue;
                String explicitness = item.optString("trackExplicitness", "");
                boolean itemExplicit = "explicit".equalsIgnoreCase(explicitness);
                if (cleanMode && itemExplicit) continue;
                String title = item.optString("trackName").trim();
                if (cleanMode) {
                    String censored = item.optString("trackCensoredName").trim();
                    if (!censored.isEmpty()) title = censored;
                }
                String artist = item.optString("artistName").trim();
                if (title.isEmpty()) continue;
                String dedupKey = (title + "|" + artist).toLowerCase(Locale.ROOT);
                if (!seen.add(dedupKey)) continue;
                String trackId = String.valueOf(item.optLong("trackId", i + 1L));
                URI artwork = artworkUri(item.optString("artworkUrl100"));
                String album = item.optString("collectionName").trim();
                String released = item.optString("releaseDate").trim();
                Track track = new Track(title, artist, "itunes:" + trackId, null, "", artwork,
                    album, released, itemExplicit);
                out.add(new SearchResult(track, album, item.optInt("trackTimeMillis", 0)));
            }
            return out;
        } catch (JSONException error) {
            throw new IOException("The search server sent an unexpected response.", error);
        } finally {
            connection.disconnect();
        }
    }

    static boolean isTrackExplicitLookup(String title, String artist) {
        if (title == null || title.trim().isEmpty()) return false;
        String cleanT = LyricsService.cleanTitle(title);
        String cleanA = LyricsService.cleanArtist(artist);
        String q = cleanA.isEmpty() ? cleanT : (cleanT + " " + cleanA);
        try {
            URI uri = URI.create(
                "https://itunes.apple.com/search?media=music&entity=song&limit=6&term="
                    + URLEncoder.encode(q.trim(), "UTF-8"));
            HttpURLConnection connection = connect(uri);
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(2500);
            try {
                JSONObject root = readJson(connection);
                JSONArray results = root.optJSONArray("results");
                if (results == null) return false;
                String normT = cleanT.toLowerCase(Locale.ROOT);
                boolean sawExplicit = false;
                boolean sawCleaned = false;
                for (int i = 0; i < results.length(); i++) {
                    JSONObject item = results.optJSONObject(i);
                    if (item == null) continue;
                    String itemTitle = LyricsService.cleanTitle(item.optString("trackName")).toLowerCase(Locale.ROOT);
                    if (!itemTitle.equals(normT) && !itemTitle.contains(normT) && !normT.contains(itemTitle)) {
                        continue;
                    }
                    String exp = item.optString("trackExplicitness", "");
                    if ("explicit".equalsIgnoreCase(exp)) sawExplicit = true;
                    else if ("cleaned".equalsIgnoreCase(exp)) sawCleaned = true;
                }
                return sawExplicit || sawCleaned;
            } finally {
                connection.disconnect();
            }
        } catch (IOException | JSONException | IllegalArgumentException ignored) {
            return false;
        }
    }

    private OnlineService() { }
}
