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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * {@link HttpFetcher} on top of {@link HttpClient}: connect and request timeouts, no redirects
 * (so only the fixed host of a source is ever contacted), https only, bounded response size.
 */
public final class JdkHttpFetcher implements HttpFetcher {
    static final int MAX_BODY = 1024 * 1024;

    private final HttpClient _client;
    private final Duration _timeout;
    private final Set<String> _allowedHosts;

    public JdkHttpFetcher(Duration timeout, Set<String> allowedHosts) {
        _timeout = timeout;
        _allowedHosts = Set.copyOf(allowedHosts);
        _client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public String get(URI uri, Map<String, String> headers) throws IOException {
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || !_allowedHosts.contains(host)) {
            throw new IOException("refusing to contact host " + host);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(_timeout)
                .header("Accept", "application/json")
                .header("User-Agent", "DrFTPD")
                .GET();
        headers.forEach(builder::header);
        HttpResponse<byte[]> response;
        try {
            response = _client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(host + ": interrupted");
        } catch (IOException e) {
            // Never pass the original message on: it may contain the URI and so the API key
            throw new IOException(host + ": " + e.getClass().getSimpleName());
        }
        if (response.statusCode() != 200) {
            throw new IOException(host + ": HTTP " + response.statusCode());
        }
        byte[] body = response.body();
        if (body.length > MAX_BODY) {
            throw new IOException(host + ": response too large");
        }
        return new String(body, StandardCharsets.UTF_8);
    }
}
