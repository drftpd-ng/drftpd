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
package org.drftpd.traffic.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.permissions.Permission;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.FileHandle;

import java.io.FileNotFoundException;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * @author CyBeR
 * @version $Id: TrafficType.java 1925 2009-06-15 21:46:05Z CyBeR $
 */

public abstract class TrafficType {
    protected static final Logger logger = LogManager.getLogger(TrafficType.class);

    private final String _type;
    private final String _name;
    private final long _maxspeed;
    private final long _minspeed;
    private String _include;
    private final String _exclude;
    private final Permission _perms;
    private final boolean _up;
    private final boolean _dn;
    private final int _activateAt;
    private final long _stallTime;
    private final long _grace;

    /*
     * Loads all the .conf information for the specific type
     */
    public TrafficType(Properties p, int confnum, String type) {
        _type = type;

        if ((_name = p.getProperty(confnum + ".name", "").trim()).isEmpty()) {
            throw new RuntimeException("Invalid Name for " + confnum + ".name - Skipping Config");
        }

        try {
            _maxspeed = Integer.parseInt(p.getProperty(confnum + ".maxspeed", "0").trim()) * 1000;
        } catch (NumberFormatException e) {
            throw new RuntimeException("Invalid MaxSpeed for " + confnum + ".maxspeed - Skipping Config");
        }

        try {
            _minspeed = Integer.parseInt(p.getProperty(confnum + ".minspeed", "0").trim()) * 1000;
        } catch (NumberFormatException e) {
            throw new RuntimeException("Invalid MinSpeed for " + confnum + ".minspeed - Skipping Config");
        }

        _perms = new Permission(p.getProperty(confnum + ".perms", "").trim());

        _include = p.getProperty(confnum + ".include", "").trim();
        if (_include.equals("*")) {
            _include = ".*";
        }
        try {
            Pattern.compile(_include);
        } catch (PatternSyntaxException e) {
            throw new RuntimeException("Invalid Regex For " + confnum + ".include - Skipping Config");
        }


        _exclude = p.getProperty(confnum + ".exclude", "").trim();
        if ((_exclude.equals(".*")) || (_exclude.equals("*"))) {
            throw new RuntimeException("Cannot Exclude Every Path for " + confnum + ".exclude - Skipping Config");
        }
        try {
            Pattern.compile(_exclude);
        } catch (PatternSyntaxException e) {
            throw new RuntimeException("Invalid Regex For " + confnum + ".exclude - Skipping Config");
        }

        _up = p.getProperty(confnum + ".up", "false").trim().equalsIgnoreCase("true");
        _dn = p.getProperty(confnum + ".dn", "false").trim().equalsIgnoreCase("true");

        _activateAt = ActivateAt.parse(p.getProperty(confnum + ".activateat"), confnum + ".activateat", _name);
        _stallTime = TransferTimes.parse(p.getProperty(confnum + ".stalltime"), TransferTimes.MIN_STALL_SECONDS,
                confnum + ".stalltime", _name);
        warnIfRaised(confnum, _up, TransferTimes.MIN_UPLOAD_STALL_MILLIS, "uploads");
        warnIfRaised(confnum, _dn, TransferTimes.MIN_DOWNLOAD_STALL_MILLIS, "downloads");
        _grace = TransferTimes.parse(p.getProperty(confnum + ".grace"), 1, confnum + ".grace", _name);
    }

    protected String getName() {
        return _name;
    }

    protected String getType() {
        return _type;
    }

    protected Permission getPerms() {
        return _perms;
    }

    protected long getMaxSpeed() {
        return _maxspeed;
    }

    protected long getMinSpeed() {
        return _minspeed;
    }

    protected boolean checkInclude(String text) {
        try {
            return text.matches(_include);
        } catch (PatternSyntaxException e) {
            logger.debug(e);
            return true;
        }
    }

    protected boolean checkExclude(String text) {
        try {
            return text.matches(_exclude);
        } catch (PatternSyntaxException e) {
            logger.debug(e);
            return false;
        }
    }

    protected boolean getUpload() {
        return _up;
    }

    protected boolean getDownload() {
        return _dn;
    }

    /*
     * Percent of the release (SFV files) that must be complete before this type acts, 0 = always acts
     */
    protected int getActivateAt() {
        return _activateAt;
    }

    /*
     * False if x.activateat is set and the release of this file is known to be less complete than that.
     * No SFV or unknown completeness: true.
     */
    protected boolean isActivated(FileHandle file) {
        return ActivateAt.shouldAct(_activateAt, () -> SfvCompleteness.lookup(file.getParent(), file.getName()));
    }

    /*
     * Milliseconds without a byte after which this type acts, 0 = stalls are left alone
     */
    /**
     * @return x.stalltime for this direction, raised to what a healthy transfer may need; 0 = off
     */
    protected long getStallTime(boolean isStor) {
        if (_stallTime <= 0) {
            return 0;
        }
        return Math.max(_stallTime,
                isStor ? TransferTimes.MIN_UPLOAD_STALL_MILLIS : TransferTimes.MIN_DOWNLOAD_STALL_MILLIS);
    }

    protected boolean hasStallTime() {
        return _stallTime > 0;
    }

    private void warnIfRaised(int confnum, boolean used, long min, String what) {
        if (used && _stallTime > 0 && _stallTime < min) {
            logger.warn("{}.stalltime={} of traffic type '{}' is too short for {}, a healthy transfer can report "
                    + "nothing new for that long: using {} seconds for them", confnum, _stallTime / 1000, _name,
                    what, min / 1000);
        }
    }

    /*
     * Milliseconds at the start of a transfer which are not checked, neither for minspeed nor for stalls
     */
    protected long getGrace() {
        return _grace;
    }

    /*
     * True if this type applies to a transfer of this user, direction and directory
     */
    protected boolean matches(User user, String path, boolean isStor) {
        return (isStor ? getUpload() : getDownload())
                && checkInclude(path) && !checkExclude(path) && getPerms().check(user);
    }

    protected boolean doDelete(FileHandle file) {
        if (!Boolean.parseBoolean(GlobalContext.getConfig().getMainProperties().getProperty("delete.upload.on.abort", "false"))) {
            try {
                file.deleteUnchecked();
            } catch (FileNotFoundException e) {
                // FileDeleted - Ignore
            }
            return true;
        }
        return false;
    }

    public abstract void doAction(User user, FileHandle file, boolean isStor, long minspeed, long speed, long transfered, BaseFtpConnection conn, String slaveName);

}