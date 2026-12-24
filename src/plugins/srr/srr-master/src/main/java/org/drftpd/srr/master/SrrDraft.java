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
package org.drftpd.srr.master;

import org.drftpd.srr.common.RarVolumeHeaders;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Everything read for an SRR so far. When samples are missing, a later try goes on from here and asks the slaves only
 * for them.
 */
final class SrrDraft {

    /** Files of the release directory with their sizes, to see if it is still the same release. */
    final Map<String, Long> files;
    final Map<String, byte[]> stored;
    final List<String> volumes;
    final List<RarVolumeHeaders> headers;

    /** SRS files by their name in the SRR ("Sample/x.srs"). */
    final Map<String, byte[]> samples = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    /** Samples a slave was asked for. */
    final Set<String> asked = new HashSet<>();
    /** Samples not to ask for again: in the SRR, or without usable data. */
    final Set<String> done = new HashSet<>();

    SrrDraft(Map<String, Long> files, Map<String, byte[]> stored, List<String> volumes,
             List<RarVolumeHeaders> headers) {
        this.files = files;
        this.stored = stored;
        this.volumes = volumes;
        this.headers = headers;
    }
}
