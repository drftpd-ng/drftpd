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

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * What a glftpd installation becomes in DrFTPD: the groups and users to create, the permission file to
 * review, and one item for everything which is changed or has no equivalent.
 */
public final class GlftpdPlan {

    /** Maps directly, maps with a change, or has no equivalent. */
    public enum Level {
        DIRECT, CHANGE, NONE
    }

    public record Item(Level level, String source, int line, String text) {

        public String toLine() {
            return String.format("%-6s %s%s: %s", level, source, line > 0 ? ":" + line : "", text);
        }
    }

    public static final class GroupPlan {
        final String name;
        Integer slots;
        Integer leechSlots;

        GroupPlan(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public Integer getSlots() {
            return slots;
        }

        public Integer getLeechSlots() {
            return leechSlots;
        }
    }

    /** A user to create. Fields left null take the value of defaultuser.conf. */
    public static final class UserPlan {
        final String name;
        /** the glftpd hash of the password, null if there is none that can be imported. Never printed. */
        String passwordHash;
        String primaryGroup;
        final List<String> groups = new ArrayList<>();
        final List<String> adminOf = new ArrayList<>();
        final List<String> masks = new ArrayList<>();
        Float ratio;
        long credits;
        String tagline;
        String comment;
        Date created;
        Integer maxLogins;
        Integer maxLoginsIp;
        Integer maxSimDown;
        Integer maxSimUp;
        Integer idleTime;

        UserPlan(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public String getPasswordHash() {
            return passwordHash;
        }

        public String getPrimaryGroup() {
            return primaryGroup;
        }

        /** Every group of the user, the primary one included */
        public List<String> getGroups() {
            return groups;
        }

        public List<String> getAdminOf() {
            return adminOf;
        }

        public List<String> getMasks() {
            return masks;
        }

        public Float getRatio() {
            return ratio;
        }

        public long getCredits() {
            return credits;
        }

        public String getTagline() {
            return tagline;
        }

        public String getComment() {
            return comment;
        }

        public Date getCreated() {
            return created;
        }

        public Integer getMaxLogins() {
            return maxLogins;
        }

        public Integer getMaxLoginsIp() {
            return maxLoginsIp;
        }

        public Integer getMaxSimDown() {
            return maxSimDown;
        }

        public Integer getMaxSimUp() {
            return maxSimUp;
        }

        public Integer getIdleTime() {
            return idleTime;
        }
    }

    private final List<GroupPlan> _groups = new ArrayList<>();
    private final List<UserPlan> _users = new ArrayList<>();
    private final List<Item> _items = new ArrayList<>();
    private final List<String> _permissions = new ArrayList<>();

    public List<GroupPlan> getGroups() {
        return _groups;
    }

    public List<UserPlan> getUsers() {
        return _users;
    }

    public List<Item> getItems() {
        return _items;
    }

    /** The lines of the permission file to review */
    public List<String> getPermissions() {
        return _permissions;
    }

    public long count(Level level) {
        return _items.stream().filter(i -> i.level() == level).count();
    }

    public String summary() {
        return _users.size() + " users and " + _groups.size() + " groups can be created. "
                + count(Level.DIRECT) + " DIRECT, " + count(Level.CHANGE) + " CHANGE, " + count(Level.NONE) + " NONE";
    }
}
