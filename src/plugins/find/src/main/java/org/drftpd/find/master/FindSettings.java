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
package org.drftpd.find.master;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.vfs.DirectoryHandle;

public class FindSettings {

    private boolean _quiet;

    private DupeUtils.KeepPolicy _dupe;
    private final String _dupeExclude;
    private final String _dupeMinAge;
    private String _fileOnlyOption;

    private int _limit;
    private int _maxLimit;

    private DirectoryHandle _dirHandle;

    public FindSettings(CommandRequest request) {

        _limit = Integer.parseInt(request.getProperties().getProperty("limit.default", "5"));
        _maxLimit = Integer.parseInt(request.getProperties().getProperty("limit.max", "20"));

        _quiet = false;

        _dupe = null;
        _dupeExclude = request.getProperties().getProperty("dupe.exclude");
        _dupeMinAge = request.getProperties().getProperty("dupe.min.age");
        _fileOnlyOption = null;

        // We by default initialize to root!
        _dirHandle = GlobalContext.getGlobalContext().getRoot();
    }

    public boolean getQuiet() {
        return _quiet;
    }

    public void setQuiet(boolean quiet) {
        _quiet = quiet;
    }

    /**
     * @return the keep policy when the -dupe option is used, null otherwise
     */
    public DupeUtils.KeepPolicy getDupe() {
        return _dupe;
    }

    public void setDupe(DupeUtils.KeepPolicy dupe) {
        _dupe = dupe;
    }

    public String getDupeExclude() {
        return _dupeExclude;
    }

    /**
     * @return the configured dupe.min.age in minutes, null when not configured
     */
    public String getDupeMinAge() {
        return _dupeMinAge;
    }

    /**
     * @return the last given option that restricts the results to files (e.g. -f), null when none
     */
    public String getFileOnlyOption() {
        return _fileOnlyOption;
    }

    public void setFileOnlyOption(String option) {
        _fileOnlyOption = option;
    }

    public int getLimit() {
        return _limit;
    }

    public void setLimit(int limit) {
        _limit = limit;
    }

    public int getMaxLimit() {
        return _maxLimit;
    }

    public void setMaxLimit(int maxLimit) {
        _maxLimit = maxLimit;
    }

    public DirectoryHandle getDirectoryHandle() {
        return _dirHandle;
    }

    public void setDirectoryHandle(DirectoryHandle dirHandle) {
        _dirHandle = dirHandle;
    }
}
