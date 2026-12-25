package org.drftpd.master.config;

import java.io.File;
import java.util.Properties;

/**
 * A ConfigManager for the tests of this plugin: the given perms file and an empty master.conf.
 */
public class FindTestConfig extends ConfigManager {

    private final File _permsFile;

    public FindTestConfig(File permsFile) {
        _permsFile = permsFile;
    }

    @Override
    File resolvePermsFile() {
        return _permsFile;
    }

    @Override
    Properties readMainProperties() {
        return new Properties();
    }
}
