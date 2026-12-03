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
package org.drftpd.master.sitebot.config;

import org.drftpd.common.util.GlobPattern;
import org.drftpd.master.vfs.InodeHandle;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;


/**
 * @author djb61
 * @version $Id$
 */
public class PathMatcher {

    private Pattern _globPat;
    private Pattern _regexPat;

    private final boolean _regex;

    private final String _pathPattern;

    public PathMatcher(String pathPattern, boolean regex) throws PatternSyntaxException {
        if (regex) {
            _regexPat = Pattern.compile(pathPattern, Pattern.CASE_INSENSITIVE);
        } else {
            _globPat = GlobPattern.compile(pathPattern);
        }
        _regex = regex;
        _pathPattern = pathPattern;
    }

    public boolean checkPath(InodeHandle inode) {
        String path = inode.isDirectory() ? inode.getPath() + "/" : inode.getPath();

        if (_regex) {
            Matcher m = _regexPat.matcher(path);
            return m.matches();
        } else {
            Matcher m = _globPat.matcher(path);
            return m.matches();
        }
    }

    public String getPathSuffix() {
        int index = _pathPattern.lastIndexOf('/');
        return _pathPattern.substring(0, index);
    }

    public String getRelativePath(InodeHandle inode) {
        if (_regex) {
            String path = inode.getPath() + "/";
            Matcher m = _regexPat.matcher(path);
            if (m.matches()) {
                try {
                    String announce = m.group("announce");
                    if (announce != null) {
                        return announce;
                    }
                } catch (IllegalArgumentException e) {
                    // No "announce" group specified in regex, this is fine
                }
                try {
                    String truncate = m.group("truncate");
                    if (truncate != null) {
                        // A truncate group longer than the path would throw, keep the name instead
                        return truncate.length() < inode.getPath().length()
                                ? inode.getPath().substring(truncate.length()) : inode.getName();
                    }
                } catch (IllegalArgumentException e) {
                    // No "truncate" group specified in regex, this is fine
                }
            }
            return path;
        } else {
            // The pattern prefix can be as long as the path itself (a dated directory matched by
            // "/SEC/****-****/*"): substring would throw or return "", announce the name instead.
            String path = inode.getPath();
            int start = getPathSuffix().length() + 1;
            return start >= path.length() ? inode.getName() : path.substring(start);
        }
    }
}
