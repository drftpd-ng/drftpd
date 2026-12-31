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
package org.drftpd.master.glftpd;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.exceptions.DuplicateElementException;
import org.drftpd.common.util.HostMask;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.usermanager.AbstractUserManager;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUserManager;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Creates the groups and users of a {@link GlftpdPlan}. An existing user or group is never changed.
 */
public final class GlftpdImporter {

    private static final Logger logger = LogManager.getLogger(GlftpdImporter.class);

    private final AbstractUserManager _users;
    private final Properties _defaults;
    private final PermissionGroups.Rights _rights;
    private final boolean _apply;
    private final List<String> _report = new ArrayList<>();
    /* glftpd name to the group in DrFTPD, created by this run or there before. Absent: not usable */
    private final Map<String, Group> _groups = new HashMap<>();
    /* groups the permissions name: nobody is put into them */
    private final Set<String> _refused = new HashSet<>();
    private final List<String> _newGroups = new ArrayList<>();
    private final SecureRandom _random = new SecureRandom();
    private int _createdUsers;
    private int _failures;

    /**
     * @param defaults defaultuser.conf, for what glftpd does not say
     * @param rights   the group and user names which the permissions of DrFTPD use, see {@link PermissionGroups}
     * @param apply    false only tells what would happen
     */
    public GlftpdImporter(AbstractUserManager users, Properties defaults, PermissionGroups.Rights rights,
                          boolean apply) {
        _users = users;
        _defaults = defaults;
        _rights = rights;
        _apply = apply;
    }

    /**
     * @return one line per group and user, and a summary
     */
    public List<String> run(GlftpdPlan plan) {
        for (GlftpdPlan.GroupPlan group : plan.getGroups()) {
            group(group);
        }
        boolean needNoGroup = plan.getUsers().stream().anyMatch(u -> u.getGroups().contains(GlftpdConverter.NO_GROUP));
        if (needNoGroup && plan.getGroups().stream().noneMatch(g -> g.getName().equals(GlftpdConverter.NO_GROUP))) {
            group(new GlftpdPlan.GroupPlan(GlftpdConverter.NO_GROUP));
        }
        for (GlftpdPlan.UserPlan user : plan.getUsers()) {
            user(user);
        }
        _report.add((_apply ? "Created " : "Would create ") + _createdUsers + " users and " + _newGroups.size()
                + " groups" + (_failures > 0 ? ", " + _failures + " failed" : ""));
        return _report;
    }

    private Group existingGroup(String name) {
        try {
            return _users.getGroupByName(name);
        } catch (Exception e) {
            return null;
        }
    }

    private void group(GlftpdPlan.GroupPlan plan) {
        String name = plan.getName();
        String file = _rights.groups().get(name.toLowerCase(Locale.ROOT));
        // siteop and exempt are only ever filled by the flags of glftpd, which mean the same
        if (file != null && !name.equals("siteop") && !name.equals("exempt")) {
            if (_refused.add(name)) {
                _report.add("group " + name + ": not created and nobody added to it: the permissions of DrFTPD "
                        + "name it (" + file + "), its members would get those rights");
            }
            return;
        }
        try {
            _users.checkNewGroupName(name, null);
        } catch (Exception e) {
            Group existing = existingGroup(name);
            if (existing != null && existing.getName().equals(name)) {
                _groups.put(name, existing);
                _report.add("group " + name + ": exists, left untouched (check what its members may do)");
            } else {
                _report.add("group " + name + ": not created: " + e.getMessage());
            }
            return;
        }
        if (!_apply) {
            _newGroups.add(name);
            _report.add("group " + name + ": would be created");
            return;
        }
        Group group = null;
        try {
            group = _users.createGroup(name);
            group.setGroupSlots(plan.getSlots() == null ? 0 : plan.getSlots());
            group.setLeechSlots(plan.getLeechSlots() == null ? 0 : plan.getLeechSlots());
            group.setCreated(new Date());
            group.commit();
            _groups.put(name, group);
            _newGroups.add(name);
            _report.add("group " + name + ": created");
            logger.info("glftpd import: created group {}", name);
        } catch (Exception e) {
            _failures++;
            if (group != null) {
                _users.deleteGroup(name);
            }
            logger.error("glftpd import: unable to create group {}", name, e);
            _report.add("group " + name + ": FAILED: " + e.getMessage());
        }
    }

    private void user(GlftpdPlan.UserPlan plan) {
        String name = plan.getName();
        try {
            _users.checkNewUserName(name, null);
        } catch (Exception e) {
            _report.add("user " + name + ": left untouched: " + e.getMessage());
            missingAdmin(plan);
            return;
        }
        String file = _rights.users().get(name);
        if (file != null) {
            _report.add("user " + name + ": not created: the permissions of DrFTPD name -" + name + " (" + file
                    + "), the account would get those rights");
            return;
        }
        boolean keepsPassword = canKeepPassword(plan);
        String password = keepsPassword ? "keeps the password"
                : "needs a new password (SITE CHPASS " + name + " <password>)";
        if (!_apply) {
            _createdUsers++;
            _report.add("user " + name + ": would be created, " + password);
            return;
        }
        try {
            create(plan, keepsPassword);
            _createdUsers++;
            _report.add("user " + name + ": created, " + password);
            logger.info("glftpd import: created user {}", name);
        } catch (Exception e) {
            _failures++;
            logger.error("glftpd import: unable to create user {}", name, e);
            _report.add("user " + name + ": FAILED: " + e.getMessage());
        }
    }

    /*
     * The hash of glftpd is only taken over where DrFTPD keeps it, or turns it into something stronger at the
     * next login: never where passwords would be stored in clear text or with a fast unsalted hash.
     */
    private boolean canKeepPassword(GlftpdPlan.UserPlan plan) {
        return plan.getPasswordHash() != null && _users instanceof EncryptedBeanUserManager manager
                && manager.keepsGlftpdHashes();
    }

    private String randomPassword() {
        byte[] bytes = new byte[32];
        _random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private int number(String key, String fallback) {
        return Integer.parseInt(_defaults.getProperty(key, fallback).trim());
    }

    private static <T> void set(User user, Key<T> key, T value) {
        user.getKeyedMap().setObject(key, value);
    }

    /*
     * Whether an earlier, interrupted run should have made the user an admin can't be told from the group, so
     * this is only reported.
     */
    private void missingAdmin(GlftpdPlan.UserPlan plan) {
        User user;
        try {
            user = _users.getUserByName(plan.getName());
        } catch (Exception e) {
            return;
        }
        for (String name : plan.getAdminOf()) {
            Group group = _groups.get(name);
            if (group != null && !group.isAdmin(user)) {
                _report.add("user " + plan.getName() + ": is group admin of " + name + " in glftpd but not here, "
                        + "if that is wanted: SITE CHANGEGROUPADMIN " + name + " " + plan.getName());
            }
        }
    }

    private void create(GlftpdPlan.UserPlan plan, boolean keepsPassword) throws Exception {
        // everything which can fail on a bad defaultuser.conf before the account exists
        float ratio = plan.getRatio() != null ? plan.getRatio()
                : Float.parseFloat(_defaults.getProperty("ratio", "3.0").trim());
        int maxLogins = plan.getMaxLogins() != null ? plan.getMaxLogins() : number("max_logins", "2");
        int maxLoginsIp = plan.getMaxLoginsIp() != null ? plan.getMaxLoginsIp() : number("max_logins_ip", "2");
        int maxSimUp = plan.getMaxSimUp() != null ? plan.getMaxSimUp() : number("max_uploads", "2");
        int maxSimDown = plan.getMaxSimDown() != null ? plan.getMaxSimDown() : number("max_downloads", "2");
        int idleTime = plan.getIdleTime() != null ? plan.getIdleTime() : number("idle_time", "300");
        String tagline = plan.getTagline() != null ? plan.getTagline()
                : _defaults.getProperty("tagline", "No tagline set.");

        // no user without a group
        if (!_groups.containsKey(plan.getPrimaryGroup()) && !_groups.containsKey(GlftpdConverter.NO_GROUP)) {
            group(new GlftpdPlan.GroupPlan(GlftpdConverter.NO_GROUP));
        }
        Group primary = _groups.get(plan.getPrimaryGroup());
        if (primary == null) {
            primary = _groups.get(GlftpdConverter.NO_GROUP);
            _report.add("user " + plan.getName() + ": group " + plan.getPrimaryGroup() + " is not used");
        }
        if (primary == null) {
            throw new IllegalStateException("there is no group for the user, neither its own nor NoGroup");
        }
        Group main = primary;
        List<Group> groups = new ArrayList<>();
        for (String name : plan.getGroups()) {
            if (name.equals(plan.getPrimaryGroup())) {
                continue;
            }
            Group group = _groups.get(name);
            if (group == null) {
                _report.add("user " + plan.getName() + ": not added to " + name);
            } else if (group != main) {
                groups.add(group);
            }
        }
        // ident and host, so that "1.2.3.4" and "*@1.2.3.4" are one mask
        Map<HostMask, String> masks = new LinkedHashMap<>();
        for (String mask : plan.getMasks()) {
            HostMask parsed = new HostMask(mask);
            if (!masks.keySet().stream().anyMatch(parsed::equals)) {
                masks.put(parsed, mask);
            }
        }
        String password = randomPassword();

        // saved once, when complete: an account is never on disk without its password
        User user = _users.createUser(plan.getName(), created -> {
            created.setPassword(password);
            if (keepsPassword) {
                ((EncryptedBeanUser) created).setGlftpdPasswordHash(plan.getPasswordHash());
            }
            set(created, UserManagement.CREATED, plan.getCreated() != null ? plan.getCreated() : new Date());
            set(created, UserManagement.LASTSEEN, new Date());
            set(created, UserManagement.BANTIME, new Date());
            set(created, UserManagement.COMMENT, plan.getComment());
            set(created, UserManagement.IRCIDENT, "");
            set(created, UserManagement.TAGLINE, tagline);
            set(created, UserManagement.RATIO, ratio);
            set(created, UserManagement.MAXLOGINS, maxLogins);
            set(created, UserManagement.MAXLOGINSIP, maxLoginsIp);
            set(created, UserManagement.MAXSIMUP, maxSimUp);
            set(created, UserManagement.MAXSIMDN, maxSimDown);
            set(created, UserManagement.WKLYALLOTMENT, 0L);
            set(created, UserManagement.MONTHLYALLOTMENT, 0L);
            created.setIdleTime(idleTime);
            created.setCredits(plan.getCredits());
            created.setGroup(main);
            for (Group group : groups) {
                try {
                    created.addSecondaryGroup(group);
                } catch (DuplicateElementException e) {
                    throw new IllegalStateException("group " + group.getName() + " twice", e);
                }
            }
            for (String mask : masks.values()) {
                try {
                    created.addIPMask(mask);
                } catch (DuplicateElementException e) {
                    throw new IllegalStateException("IP mask " + mask + " twice", e);
                }
            }
        });

        for (String name : plan.getAdminOf()) {
            Group group = _groups.get(name);
            if (group != null && _newGroups.contains(name)) {
                group.addAdmin(user);
                group.commit();
            } else {
                _report.add("user " + plan.getName() + ": not made group admin of " + name
                        + ", an existing group is not changed");
            }
        }
    }
}
