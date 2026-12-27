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
package org.drftpd.common.util;

import java.net.InetAddress;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * @author mog
 * @version $Id$
 */
public class HostMask {

    private String _hostMask;

    private String _identMask;

    public HostMask(String string) {
        int pos = string.indexOf('@');

        if (pos == -1) {
            _identMask = "*";
            _hostMask = string;
        } else {
            _identMask = string.substring(0, pos);
            _hostMask = string.substring(pos + 1);
        }
        if (_identMask.equals("")) {
            _identMask = "*";
        }
        if (_hostMask.equals("")) {
            _hostMask = "*";
        }
    }

    public boolean equals(Object obj) {
        if (!(obj instanceof HostMask)) {
            return false;
        }

        HostMask h = (HostMask) obj;
        return h.getIdentMask().equals(getIdentMask())
                && h.getHostMask().equals(getHostMask());
    }

    public String getHostMask() {
        return _hostMask;
    }

    public String getIdentMask() {
        return _identMask;
    }

    public String getMask() {
        return getIdentMask() + "@" + getHostMask();
    }

    /**
     * Is ident used?
     *
     * @return false is ident mask equals "*"
     */
    public boolean isIdentMaskSignificant() {
        return !_identMask.equals("*");
    }

    public boolean matchesHost(InetAddress a) throws PatternSyntaxException {
        Pattern p = GlobPattern.compile(getHostMask());

        return (p.matcher(a.getHostAddress()).matches() || p.matcher(a.getHostName()).matches());
    }

    public boolean matchesIdent(String ident) throws PatternSyntaxException {
        if (ident == null) {
            ident = "";
        }

        return !isIdentMaskSignificant() || GlobPattern.matches(getIdentMask(), ident);
    }

    /**
     * Checks that both parts of the mask can be used to match. A mask such as "x@[.a.example" can't: it has a
     * "[" without its "]".
     *
     * @throws PatternSyntaxException when the ident or the host part is not a valid pattern
     */
    public void checkSyntax() throws PatternSyntaxException {
        GlobPattern.compile(getIdentMask());
        GlobPattern.compile(getHostMask());
    }

    public String toString() {
        return _identMask + "@" + _hostMask;
    }
}
