/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.drftpd.imdb.master.search;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link HttpFetcher} on top of {@link HttpClient}: one overall deadline (connect, headers and
 * body), no redirects (so only the fixed host of a source is ever contacted), https only, and a body
 * read in a stream and refused once it passes {@link #MAX_BODY}. One client is shared by all fetchers,
 * so a reload of imdb.conf does not leave clients behind.
 */
public final class JdkHttpFetcher implements HttpFetcher {
    static final int MAX_BODY = 1024 * 1024;

    private static final ExecutorService BODY_READERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "IMDB search body reader");
        t.setDaemon(true);
        return t;
    });

    private static final class Shared {
        // The overall deadline below enforces search.timeout; this only bounds a stuck connect
        static final HttpClient CLIENT = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(60))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private final Duration _timeout;
    private final Set<String> _allowedHosts;

    public JdkHttpFetcher(Duration timeout, Set<String> allowedHosts) {
        _timeout = timeout;
        _allowedHosts = Set.copyOf(allowedHosts);
    }

    @Override
    public String get(URI uri, Map<String, String> headers) throws IOException {
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || !_allowedHosts.contains(host)) {
            throw new IOException("refusing to contact host " + host);
        }
        long deadline = System.nanoTime() + _timeout.toNanos();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(_timeout)
                .header("Accept", "application/json")
                .header("User-Agent", "DrFTPD")
                .GET();
        headers.forEach(builder::header);

        CompletableFuture<HttpResponse<InputStream>> sent =
                Shared.CLIENT.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response = await(sent, deadline, host, null);
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException(host + ": HTTP " + response.statusCode());
            }
            CompletableFuture<byte[]> body = CompletableFuture.supplyAsync(() -> {
                try {
                    return readCapped(in, MAX_BODY);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, BODY_READERS);
            return new String(await(body, deadline, host, in), StandardCharsets.UTF_8);
        }
    }

    /**
     * Waits for the future until the deadline. On timeout the future is cancelled and the body
     * stream (if any) closed, which ends a blocked read. Messages never contain the URI.
     */
    private static <T> T await(CompletableFuture<T> future, long deadline, String host, InputStream toClose)
            throws IOException {
        try {
            return future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            if (toClose != null) {
                toClose.close();
            }
            throw new IOException(host + ": timed out");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException(host + ": interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() instanceof UncheckedIOException u ? u.getCause() : e.getCause();
            if (cause instanceof BodyTooLargeException) {
                throw new IOException(host + ": response too large");
            }
            // Never pass the original message on: it may contain the URI and so the API key
            throw new IOException(host + ": " + (cause == null ? "error" : cause.getClass().getSimpleName()));
        }
    }

    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException() {
            super("response too large");
        }
    }

    /**
     * Reads the stream, refusing it as soon as it is longer than max bytes.
     */
    static byte[] readCapped(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > max) {
                throw new BodyTooLargeException();
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
}
