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
package org.drftpd.master.sitebot.plugins.sysop;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.event.ReloadEvent;

import java.util.HashMap;
import java.util.Properties;

/**
 * SysopManager is a class that handles the sysop configuration.
 *
 * @author scitz0
 */
public class SysopManager implements PluginInterface {
    private static final Logger logger = LogManager.getLogger(SysopManager.class);

    /** Replaced as a whole on load, so a reload never leaves it half filled */
    public static volatile HashMap<String, Integer> CONFIG;

    private static final String[] LOGIN_KEYS = {"PASS", "IDNT", "USER"};
    private static final String[] SITE_KEYS = {"ADDIP", "ADDUSER", "BAN", "CHANGE", "CHGRP", "CHPASS", "DELIP",
            "DELUSER", "GADDUSER", "GIVE", "GRPREN", "KICK", "PASSWD", "PURGE", "READD", "RENUSER", "TAGLINE",
            "TAKE", "UNBAN"};
    /** 1 = don't show anything */
    private static final int HIDE = 1;

    /**
     * @return true if the client name of a login is announced, off unless sysop.conf says otherwise
     */
    static boolean showClient() {
        Integer value = CONFIG == null ? null : CONFIG.get("CLIENT");
        return value != null && (value == 0 || value == 2);
    }

    /**
     * @return the value of the key, {@code missing} if it is not set. A value that is not 0, 1, 2 or 3 is
     * logged and counts as 1: better not show a message than one the admin may have wanted to hide.
     */
    static int setting(Properties cfg, String key, int missing) {
        String value = cfg.getProperty(key);
        if (value == null) {
            return missing;
        }
        return switch (value.trim()) {
            case "0" -> 0;
            case "1" -> HIDE;
            case "2" -> 2;
            case "3" -> 3;
            default -> {
                logger.warn("sysop.conf: invalid value '{}' for {}, expected 0, 1, 2 or 3: using 1 (don't show)",
                        value, key);
                yield HIDE;
            }
        };
    }

    public void startPlugin() {
        loadConf();
        // Subscribe to events
        AnnotationProcessor.process(this);
        logger.debug("Loaded the Sysop plugin successfully");
    }

    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        logger.debug("Unloaded the Sysop plugin successfully");
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        loadConf();
    }

    Properties readConf() {
        return ConfigLoader.loadPluginConfig("sysop.conf");
    }

    private void loadConf() {
        Properties cfg = readConf();
        HashMap<String, Integer> config = new HashMap<>();
        for (String key : LOGIN_KEYS) {
            config.put(key, setting(cfg, key, 0));
        }
        for (String key : SITE_KEYS) {
            config.put(key, setting(cfg, key, 0));
        }
        config.put("CLIENT", setting(cfg, "CLIENT", HIDE));
        CONFIG = config;
    }
}
