package org.songsync.mobile;

import android.media.MediaDataSource;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded random access to a progressive HTTPS audio file. */
final class HttpRangeAudioSource extends MediaDataSource {
    private static final int BLOCK_BYTES = 64 * 1024;
    private static final long MAX_BYTES = 48L * 1024 * 1024;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");

    private final URI uri;
    private final Map<String, String> headers;
    private final Map<Long, byte[]> blocks = new LinkedHashMap<>(5, 0.75f, true);
    private volatile boolean closed;
    private volatile IOException failure;
    private long length = -1;

    HttpRangeAudioSource(URI uri, Map<String, String> headers) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Audio streaming requires an HTTPS source.");
        }
        this.uri = uri;
        this.headers = new LinkedHashMap<>(headers);
    }

    @Override
    public synchronized long getSize() throws IOException {
        if (closed) throw new IOException("Audio stream closed.");
        if (length < 0) block(0);
        return length;
    }

    @Override
    public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) throw new IOException("Audio stream closed.");
        if (size == 0) return 0;
        if (position < 0) throw new IOException("Invalid audio range.");
        if (position >= getSize()) return -1;
        long start = position - position % BLOCK_BYTES;
        byte[] bytes = block(start);
        int within = (int) (position - start);
        int count = Math.min(size, bytes.length - within);
        System.arraycopy(bytes, within, buffer, offset, count);
        return count;
    }

    private byte[] block(long start) throws IOException {
        byte[] existing = blocks.get(start);
        if (existing != null) return existing;
        try {
            byte[] data = readRangeWithRetry(() -> fetchBlock(start), () -> !closed);
            blocks.put(start, data);
            if (blocks.size() > 4) blocks.remove(blocks.keySet().iterator().next());
            return data;
        } catch (IOException error) {
            failure = error;
            throw error;
        }
    }

    interface RangeRead {
        byte[] read() throws IOException;
    }

    static byte[] readRangeWithRetry(RangeRead request, BooleanSupplier active) throws IOException {
        try {
            return request.read();
        } catch (IOException error) {
            if (!active.getAsBoolean() || (!(error instanceof EOFException) && !DownloadRetry.isNetworkFailure(error))) {
                throw error;
            }
            return request.read();
        }
    }

    private byte[] fetchBlock(long start) throws IOException {
        if (closed) throw new IOException("Audio stream closed.");
        long requestedEnd = start + BLOCK_BYTES - 1;
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(3500);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("Range", "bytes=" + start + "-" + requestedEnd);
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("Stream did not accept byte ranges (HTTP " + status + ").");
            }
            long size = validateRange(connection.getHeaderField("Content-Range"), start, requestedEnd, length);
            byte[] data = new byte[(int) (Math.min(requestedEnd + 1, size) - start)];
            try (InputStream input = connection.getInputStream()) {
                int read = 0;
                while (read < data.length) {
                    if (closed) throw new IOException("Audio stream closed.");
                    int count = input.read(data, read, data.length - read);
                    if (count < 0) throw new EOFException("Stream returned an incomplete audio range.");
                    read += count;
                }
            }
            length = size;
            return data;
        } finally {
            connection.disconnect();
        }
    }

    static long validateRange(String header, long requestedStart, long requestedEnd, long knownSize)
        throws IOException {
        Matcher match = CONTENT_RANGE.matcher(header == null ? "" : header);
        if (match.matches()) {
            try {
                long start = Long.parseLong(match.group(1));
                long end = Long.parseLong(match.group(2));
                long size = Long.parseLong(match.group(3));
                if (size > 0 && size <= MAX_BYTES && (knownSize < 0 || knownSize == size)
                    && start == requestedStart && end >= start && end == Math.min(requestedEnd, size - 1)) {
                    return size;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        throw new IOException("Stream returned an invalid audio range.");
    }

    IOException failure() {
        return failure;
    }

    @Override
    public void close() {
        closed = true;
    }
}
