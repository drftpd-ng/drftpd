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
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.usermanager.Group;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserManager;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser;
import org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUserManager;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Creates the groups and users of a {@link GlftpdPlan}. An existing user or group is never changed.
 */
public final class GlftpdImporter {

    private static final Logger logger = LogManager.getLogger(GlftpdImporter.class);

    private final UserManager _users;
    private final Properties _defaults;
    private final boolean _apply;
    private final List<String> _report = new ArrayList<>();
    /* glftpd name to the group in DrFTPD, created by this run or there before. Absent: not usable */
    private final Map<String, Group> _groups = new HashMap<>();
    private final List<String> _newGroups = new ArrayList<>();
    private final SecureRandom _random = new SecureRandom();
    private int _createdUsers;
    private int _failures;

    /**
     * @param defaults defaultuser.conf, for what glftpd does not say
     * @param apply    false only tells what would happen
     */
    public GlftpdImporter(UserManager users, Properties defaults, boolean apply) {
        _users = users;
        _defaults = defaults;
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
        try {
            Group group = _users.createGroup(name);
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

        User user = _users.createUser(plan.getName());
        // first of all: a new account must never be left with an empty password
        user.setPassword(randomPassword());
        if (keepsPassword) {
            ((EncryptedBeanUser) user).setGlftpdPasswordHash(plan.getPasswordHash());
        }
        set(user, UserManagement.CREATED, plan.getCreated() != null ? plan.getCreated() : new Date());
        set(user, UserManagement.LASTSEEN, new Date());
        set(user, UserManagement.BANTIME, new Date());
        set(user, UserManagement.COMMENT, plan.getComment());
        set(user, UserManagement.IRCIDENT, "");
        set(user, UserManagement.TAGLINE, tagline);
        set(user, UserManagement.RATIO, ratio);
        set(user, UserManagement.MAXLOGINS, maxLogins);
        set(user, UserManagement.MAXLOGINSIP, maxLoginsIp);
        set(user, UserManagement.MAXSIMUP, maxSimUp);
        set(user, UserManagement.MAXSIMDN, maxSimDown);
        set(user, UserManagement.WKLYALLOTMENT, 0L);
        set(user, UserManagement.MONTHLYALLOTMENT, 0L);
        user.setIdleTime(idleTime);
        user.setCredits(plan.getCredits());

        Group primary = _groups.get(plan.getPrimaryGroup());
        if (primary == null) {
            // no user without a group
            if (!_groups.containsKey(GlftpdConverter.NO_GROUP)) {
                group(new GlftpdPlan.GroupPlan(GlftpdConverter.NO_GROUP));
            }
            primary = _groups.get(GlftpdConverter.NO_GROUP);
            _report.add("user " + plan.getName() + ": group " + plan.getPrimaryGroup() + " is not there");
        }
        if (primary != null) {
            user.setGroup(primary);
        }
        for (String name : plan.getGroups()) {
            if (name.equals(plan.getPrimaryGroup())) {
                continue;
            }
            Group group = _groups.get(name);
            if (group == null) {
                _report.add("user " + plan.getName() + ": not added to " + name + ", the group is not there");
            } else {
                user.addSecondaryGroup(group);
            }
        }
        for (String mask : plan.getMasks()) {
            user.addIPMask(mask);
        }
        user.commit();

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
