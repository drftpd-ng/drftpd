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

import org.drftpd.autonuke.master.AutoNukeManager;
import org.drftpd.autonuke.master.Config;
import org.drftpd.autonuke.master.ConfigChain;
import org.drftpd.common.misc.CaseInsensitiveHashMap;

import java.util.Collection;
import java.util.List;
import java.util.Properties;

/**
 * The autonuke plugin of a {@link TestSite}, which has no autonuke classes itself.
 */
final class TestAutoNuke {

    private TestAutoNuke() {
    }

    /** Loads autonuke with these entries in its configuration */
    static void install(TestSite site, Config... types) {
        ConfigChain chain = new ConfigChain(new CaseInsensitiveHashMap<>()) {
            @Override
            public void reload() {
                // no autonuke.conf
            }

            @Override
            public Collection<Config> getConfigs() {
                return List.of(types);
            }
        };
        site.plugins.removeIf(p -> p instanceof AutoNukeManager);
        site.plugins.add(new AutoNukeManager() {
            @Override
            public ConfigChain getConfigChain() {
                return chain;
            }
        });
    }

    /** The lines of entry 1, without delays unless given */
    static Properties config(String... config) {
        Properties cfg = new Properties();
        cfg.setProperty("1.minage", "0");
        cfg.setProperty("1.nuke.delay", "0");
        for (String line : config) {
            cfg.setProperty("1." + line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        }
        return cfg;
    }

    static RulesCheckConfig rulesCheck(String... config) {
        return new RulesCheckConfig(1, config(config));
    }
}
