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
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.io.JsonData;
import org.drftpd.master.sections.def.SectionManager;
import org.drftpd.master.slavemanagement.DummyRemoteSlave;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.UserManager;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.master.vfs.perms.VFSPermissions;
import org.drftpd.rulescheck.master.rules.RuleLimits;
import org.drftpd.rulescheck.master.rules.RuleSetLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.StringTokenizer;

/**
 * A site with a virtual file system, two sections (/TV and /X) and one slave that is not connected to anything.
 */
class TestSite extends GlobalContext implements AutoCloseable {

    static final String USER = "alice";

    final RemoteSlave slave = new DummyRemoteSlave("slave1");

    /** Users with rulescheckexempt in perms.conf */
    final Set<String> exempt = new HashSet<>();

    boolean usersKnown = true;

    final List<PluginInterface> plugins = new ArrayList<>();

    private final VFSPermissions _permissions = new VFSPermissions();

    private final List<String> _sections = new ArrayList<>();
    private final Path _dir;

    TestSite(Path dir) throws Exception {
        _dir = dir;
        _gctx = this;
        _sectionManager = new SectionManager();
        _slaveManager = new SlaveManager("test") {
            @Override
            public RemoteSlave getRemoteSlave(String name) {
                return slave;
            }
        };
        Field config = GlobalContext.class.getDeclaredField("_config");
        config.setAccessible(true);
        config.set(this, proxy(ConfigInterface.class, (method, args) -> switch (method) {
            case "checkPathPermission" -> RulesCheckPermissions.EXEMPT.equals(args[0])
                    && exempt.contains(((DirectoryHandle) args[2]).getUsername());
            case "getVFSPermissions" -> _permissions;
            case "getMainProperties" -> new Properties();
            default -> throw new UnsupportedOperationException(method);
        }));
        slave.setAvailable(true);
        for (String section : List.of("/TV", "/X")) {
            delete(section);
            mkdir(section);
            _sections.add(section);
        }
    }

    private interface Answer {
        Object answer(String method, Object[] args) throws Exception;
    }

    private static <T> T proxy(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> answer.answer(method.getName(), args)));
    }

    @Override
    public UserManager getUserManager() {
        return proxy(UserManager.class, (method, args) -> {
            if (!usersKnown) {
                throw new NoSuchUserException("test");
            }
            return null;
        });
    }

    @Override
    public List<PluginInterface> getPlugins() {
        return plugins;
    }

    /** Loads autonuke with one entry in its configuration, without delays unless given */
    void autonuke(String... config) {
        RulesCheckConfig type = rulesCheckConfig(config);
        ConfigChain chain = new ConfigChain(new CaseInsensitiveHashMap<>()) {
            @Override
            public void reload() {
                // no autonuke.conf
            }

            @Override
            public Collection<Config> getConfigs() {
                return List.of(type);
            }
        };
        plugins.removeIf(p -> p instanceof AutoNukeManager);
        plugins.add(new AutoNukeManager() {
            @Override
            public ConfigChain getConfigChain() {
                return chain;
            }
        });
    }

    static RulesCheckConfig rulesCheckConfig(String... config) {
        Properties cfg = new Properties();
        cfg.setProperty("1.minage", "0");
        cfg.setProperty("1.nuke.delay", "0");
        for (String line : config) {
            cfg.setProperty("1." + line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        }
        return new RulesCheckConfig(1, cfg);
    }

    /** As stored by a version that did not have overrides and limits yet */
    static RulesCheckResult withoutPhase4Fields(RulesCheckResult result) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonData.write(out, result);
        String json = out.toString(StandardCharsets.UTF_8);
        String old = json.replaceAll(",\\s*\"_overrides\"\\s*:\\s*(\\[[^\\]]*\\]|\\{[^}]*\\})", "")
                .replaceAll(",\\s*\"_limit\"\\s*:\\s*(null|\"[^\"]*\")", "");
        if (old.equals(json) || old.contains("_overrides") || old.contains("_limit")) {
            throw new AssertionError(json);
        }
        return JsonData.read(new ByteArrayInputStream(old.getBytes(StandardCharsets.UTF_8)), RulesCheckResult.class);
    }

    /** A privpath line of perms.conf */
    void privpath(String line) {
        _permissions.handleLine("privpath", new StringTokenizer(line));
    }

    @Override
    public void close() {
        _sections.forEach(TestSite::delete);
        _gctx = null;
    }

    static void delete(String path) {
        try {
            new DirectoryHandle(path).deleteUnchecked();
        } catch (FileNotFoundException e) {
            // was not there
        }
    }

    static DirectoryHandle mkdir(String path) throws Exception {
        InodeHandle dir = new DirectoryHandle(path);
        return dir.getParent().createDirectoryUnchecked(dir.getName(), USER, "group");
    }

    FileHandle file(String path, long size) throws Exception {
        InodeHandle file = new FileHandle(path);
        FileHandle created = file.getParent().createFileUnchecked(file.getName(), USER, "group", slave);
        created.setSize(size);
        return created;
    }

    Path stateFile() {
        return _dir.resolve("rulescheck.json");
    }

    /** @param config more lines for rulescheck.conf, as key=value */
    void configure(RulesCheckManager manager, String rules, String... config) throws Exception {
        Path file = Files.writeString(_dir.resolve("tv.rules"), rules);
        Properties cfg = new Properties();
        cfg.setProperty("enabled", "true");
        cfg.setProperty("ruleset.1", "tv.rules");
        for (String line : config) {
            cfg.setProperty(line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        }
        manager.load(RulesCheckSettings.read(cfg), name -> RuleSetLoader.load(file, name, RuleLimits.DEFAULT));
    }
}
