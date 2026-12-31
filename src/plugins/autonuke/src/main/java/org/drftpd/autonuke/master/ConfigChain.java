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
package org.drftpd.autonuke.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.exceptions.FatalException;
import org.drftpd.master.vfs.DirectoryHandle;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

/**
 * @author scitz0
 */
public class ConfigChain {
    private static final Logger logger = LogManager.getLogger(ConfigChain.class);

    private static final Class<?>[] SIG = new Class<?>[]{int.class, Properties.class};

    private ArrayList<Config> _configs;

    private CaseInsensitiveHashMap<String, Class<Config>> _configsMap;

    protected ConfigChain() {
    }

    public ConfigChain(CaseInsensitiveHashMap<String, Class<Config>> configsMap) {
        _configsMap = configsMap;
        reload();
    }

    public Collection<Config> getConfigs() {
        return new ArrayList<>(_configs);
    }

    /** Checks a directory with the types that look at every new directory */
    public boolean checkConfig(DirectoryHandle dir) {
        return checkConfig(dir, sharedConfigs());
    }

    /** Checks a directory a plugin handed over to its type, with the entries of that type only */
    public boolean checkHandedOver(DirectoryHandle dir, Class<? extends Config> type) {
        return checkConfig(dir, configsOf(type));
    }

    private List<Config> sharedConfigs() {
        return getConfigs().stream().filter(config -> !config.isHandOverOnly()).toList();
    }

    private List<Config> configsOf(Class<? extends Config> type) {
        return getConfigs().stream().filter(config -> config.getClass() == type).toList();
    }

    private static boolean checkConfig(DirectoryHandle dir, List<Config> configs) {
        int configsProcessed = 0;
        for (Config config : configs) {
            ConfigData data = new ConfigData();
            if (config.handleDirectory(data, dir)) {
                // Dir processed by this config, too old or section invalid
                configsProcessed++;
            }
            if (data.getNukeItem() != null) {
                // Config found that dir should get nuked, no need to check the rest of the configs
                return true;
            }
        }
        // All configs processed?
        return configsProcessed == configs.size();
    }

    /**
     * Asks the type that made this item again. After a reload its entry is another object, or gone: then the entries of
     * the same type are asked.
     *
     * @param dir the release directory
     * @return null if it is not nuked
     */
    NukeItem checkAgain(NukeItem item, DirectoryHandle dir) {
        List<Config> configs = getConfigs().contains(item.getConfig()) ? List.of(item.getConfig())
                : configsOf(item.getHandOverType());
        return configs.stream().map(config -> config.checkAgain(item, dir)).filter(Objects::nonNull).findFirst()
                .orElse(null);
    }

    public NukeItem simpleConfigCheck(DirectoryHandle dir) {
        for (Config config : sharedConfigs()) {
            ConfigData data = new ConfigData();
            config.checkDirectory(data, dir);
            if (data.getNukeItem() != null) {
                return data.getNukeItem();
            }
        }
        return null;
    }

    public void reload() {
        reload(ConfigLoader.loadPluginConfig("autonuke.conf"));
    }

    public void reload(Properties p) {
        ArrayList<Config> configs = new ArrayList<>();
        int i = 1;

        for (; ; i++) {
            String configName = p.getProperty(i + ".type");

            if (configName == null) {
                break;
            }

            if (!_configsMap.containsKey(configName)) {
                logger.error("Can not find config '{}', check that config is added in plugin.xml", configName);
            }

            try {
                Class<Config> clazz = _configsMap.get(configName);
                Config config = clazz.getConstructor(SIG).newInstance(i, p);
                configs.add(config);
            } catch (Exception e) {
                throw new FatalException(i + ".type = " + configName, e);
            }
        }

        configs.trimToSize();
        _configs = configs;
    }

    public GlobalContext getGlobalContext() {
        return GlobalContext.getGlobalContext();
    }
}
