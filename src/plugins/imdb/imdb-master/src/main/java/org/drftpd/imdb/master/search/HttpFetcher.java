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
import java.util.Map;

/**
 * Fetches a URL as text. The production implementation is {@link JdkHttpFetcher}; tests pass
 * recorded responses instead, so no test touches the network.
 */
@FunctionalInterface
public interface HttpFetcher {
    /**
     * @return the body of a 200 response
     * @throws IOException on any failure; the message must not contain the URI (it can carry an API key)
     */
    String get(URI uri, Map<String, String> headers) throws IOException;
}
