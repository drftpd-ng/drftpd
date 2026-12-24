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
package org.drftpd.rulescheck.master.rules;

import java.util.List;
import java.util.Map;

/**
 * What the media.* checks see of a release. Without classes of the mediainfo plugin, which need not be there.
 *
 * @param files     the media files with usable data
 * @param uncertain why there can be more to know than that (a media file without data, being uploaded, damaged...), null
 *                  if there is not. No rule fails then
 */
public record MediaFiles(List<MediaFile> files, String uncertain) {

    public static final MediaFiles NONE = new MediaFiles(List.of(), null);

    /** The texts of mediainfo by name. {@code general} and the lists can be null in data of older versions */
    public record MediaFile(Map<String, String> general, List<? extends Map<String, String>> videos,
                            List<? extends Map<String, String>> audios) {
    }
}
