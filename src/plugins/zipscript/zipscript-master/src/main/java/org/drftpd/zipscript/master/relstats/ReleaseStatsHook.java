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
package org.drftpd.zipscript.master.relstats;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dataconnection.DataConnectionHandler;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;

import java.io.FileNotFoundException;
import java.util.HashSet;
import java.util.Set;

/**
 * Keeps the per-release statistics of SITE RELSTATS up to date, after the zipscript has checked the upload.
 * Off unless relstats.enabled=true in zipscript.conf.
 */
public class ReleaseStatsHook {

    private static final Logger logger = LogManager.getLogger(ReleaseStatsHook.class);

    private static final Object LOCK = new Object();

    static boolean isEnabled() {
        return ConfigLoader.loadPluginConfig("zipscript.conf").getProperty("relstats.enabled", "false")
                .trim().equalsIgnoreCase("true");
    }

    @CommandHook(commands = "doSTOR", priority = 13, type = HookType.POST)
    public void doRelStatsSTORPostHook(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 226) {
            return;
        }
        try {
            if (!isEnabled()) {
                return;
            }
            FileHandle file = response.getObject(DataConnectionHandler.TRANSFER_FILE);
            ReleaseStats.Upload upload = null;
            if (file.exists()) {
                upload = new ReleaseStats.Upload(file.getName(), file.getUsername(), file.getGroup(), file.getSize(),
                        file.getXfertime(), file.lastModified(),
                        response.getObject(DataConnectionHandler.TRANSFER_SLAVE).getName());
            }
            record(file.getParent(), upload);
        } catch (KeyNotFoundException e) {
            logger.debug("No file to record", e);
        } catch (FileNotFoundException e) {
            // the file or the directory was removed in the meantime
        } catch (RuntimeException e) {
            // statistics must never break an upload
            logger.error("Unable to record the release statistics", e);
        }
    }

    /**
     * @param upload what was just uploaded, null if it has already been deleted again
     */
    static void record(DirectoryHandle dir, ReleaseStats.Upload upload) throws FileNotFoundException {
        synchronized (LOCK) {
            ReleaseStats stats = load(dir);
            if (stats == null) {
                stats = new ReleaseStats();
            }
            if (upload != null) {
                stats.add(upload);
            }
            Set<String> files = new HashSet<>();
            for (FileHandle f : dir.getFilesUnchecked()) {
                files.add(f.getName());
            }
            stats.retain(files);
            // what the zipscript read from the .sfv; asking the slaves again is not worth it here
            try {
                stats.setMembers(dir.getPluginMetaData(SFVInfo.SFVINFO).getEntries().keySet());
            } catch (KeyNotFoundException e) {
                // no .sfv (yet): keep what is known
            }
            dir.addUntypedPluginMetaData(ReleaseStats.KEY, stats.toJson());
        }
    }

    /**
     * @return the stored statistics of the directory, null if there are none
     */
    public static ReleaseStats load(DirectoryHandle dir) throws FileNotFoundException {
        String json = dir.getUntypedPluginMetaData(ReleaseStats.KEY, String.class);
        return json == null ? null : ReleaseStats.parse(json);
    }
}
