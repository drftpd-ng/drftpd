/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.nukefilter.master;

/**
 * @author phew
 */
public class NukeFilterNukeConfig {

    private String nuker;
    private String exempts;

    public NukeFilterNukeConfig() {
        nuker = "drftpd";
        exempts = "";
    }

    public String getNuker() {
        return nuker;
    }

    public void setNuker(String nuker) {
        this.nuker = nuker;
    }

    public String getExempts() {
        return exempts;
    }

    public void setExempts(String exempts) {
        this.exempts = exempts;
    }

    public String[] getExemptsArray() {
        return exempts.split(";");
    }

}
