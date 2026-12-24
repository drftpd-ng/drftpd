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
package org.drftpd.rulescheck.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.autonuke.master.Config;
import org.drftpd.autonuke.master.ConfigData;
import org.drftpd.master.vfs.DirectoryHandle;

import java.io.FileNotFoundException;
import java.util.Properties;

/**
 * The autonuke type RulesCheck: nukes releases that break a rule with action=nuke. The reason names the rule set, its
 * version and the rule, x.nuke.reason is not used.
 */
public class RulesCheckConfig extends Config {

    private static final Logger logger = LogManager.getLogger(RulesCheckConfig.class);

    public RulesCheckConfig(int i, Properties p) {
        super(i, p);
    }

    /** The releases come from {@link RulesCheckManager}. The other types of autonuke.conf have no say in them */
    @Override
    public boolean isHandOverOnly() {
        return true;
    }

    boolean covers(DirectoryHandle dir) {
        return coversSection(dir);
    }

    /** @return whether dated and maxage of this type still include the release */
    boolean isInTime(DirectoryHandle dir) {
        try {
            return appliesTo(dir) && !isTooOld(dir);
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    @Override
    public boolean process(ConfigData configData, DirectoryHandle dir) {
        String reason = null;
        try {
            RulesCheckManager manager = RulesCheckManager.getManager();
            reason = manager == null ? null : manager.nukeReason(dir);
        } catch (RuntimeException | StackOverflowError e) {
            logger.error("{} is not nuked, the rules check failed", dir.getPath(), e);
        }
        if (reason == null) {
            return true;
        }
        // For ${var1} of x.irc, where a variable in the reason is text
        configData.addReturnData(reason.replace("${", "$${"));
        return false;
    }

    @Override
    protected String reasonFor(ConfigData configData, DirectoryHandle dir) {
        return configData.getReturnData().getLast().replace("$${", "${");
    }
}
