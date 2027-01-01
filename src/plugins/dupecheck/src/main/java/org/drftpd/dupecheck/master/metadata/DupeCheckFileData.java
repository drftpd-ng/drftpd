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
package org.drftpd.dupecheck.master.metadata;

import org.drftpd.common.dynamicdata.Key;

import java.io.Serializable;

/**
 * @author CyBeR
 * @version $id$
 */
@SuppressWarnings("serial")
public class DupeCheckFileData implements Serializable {

    public static final Key<Boolean> DUPE = new Key<>(DupeCheckFileData.class, "dupe");

}