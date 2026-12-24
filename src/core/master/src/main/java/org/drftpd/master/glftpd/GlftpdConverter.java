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

import org.drftpd.common.util.HostMask;
import org.drftpd.master.glftpd.GlftpdPlan.GroupPlan;
import org.drftpd.master.glftpd.GlftpdPlan.Item;
import org.drftpd.master.glftpd.GlftpdPlan.Level;
import org.drftpd.master.glftpd.GlftpdPlan.UserPlan;
import org.drftpd.master.usermanager.NameValidator;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Turns the files of a glftpd installation into a {@link GlftpdPlan}. Changes nothing.
 * <p>
 * The keywords of the userfiles and groupfiles are those of the files glftpd ships (ftp-data/users/glftpd,
 * default.user, default.group). The "GROUP name gadmin" and "PRIVATE name" lines are as the gltool.sh
 * script of silv3rr/docker-glftpd writes them.
 * <p>
 * Where DrFTPD can't express a restriction of glftpd, the account or the rule is left out rather than
 * converted to something which allows more.
 */
public final class GlftpdConverter {

    /** What glftpd stores: PBKDF2-HMAC-SHA1 with a salt of 4 bytes, as "$salt$hash" */
    static final Pattern PASSWORD_HASH = Pattern.compile("\\$[0-9a-fA-F]{8}\\$[0-9a-fA-F]{40}");

    /** The default group of DrFTPD and the group glftpd gives users without one */
    static final String NO_GROUP = "NoGroup";

    private static final String SITE_PATH = "/site";

    private static final Set<String> RIGHTS = Set.of("upload", "download", "makedir", "delete", "deleteown",
            "rename", "renameown");

    private static final Set<String> STATISTICS = Set.of("ALLUP", "ALLDN", "WKUP", "WKDN", "DAYUP", "DAYDN",
            "MONTHUP", "MONTHDN", "NUKE");

    /* Script name (lower case, part of the file name) to what replaces it */
    private static final String[][] SCRIPTS = {
            {"zipscript", "the zipscript plugin"}, {"pzs", "the zipscript plugin"},
            {"dupe", "the dupecheck plugin"}, {"autonuke", "the autonuke plugin"}, {"nuke", "SITE NUKE"},
            {"trial", "the trial plugin"}, {"space", "the autofreespace plugin"},
            {"archive", "the archive plugin"}, {"request", "the request plugin"}, {"req", "the request plugin"},
            {"imdb", "the imdb plugin"}, {"tvmaze", "the tvmaze plugin"}, {"speedtest", "the speedtest plugin"},
            {"who", "SITE SWHO"}, {"ngbot", "the sitebot plugin"}, {"dzsbot", "the sitebot plugin"},
            {"prebw", "the prebw plugin"}, {"pre", "SITE PRE"}, {"search", "SITE SEARCH"},
            {"undupe", "the dupecheck plugin"}};

    private final GlftpdSite _site;
    private final GlftpdPlan _plan = new GlftpdPlan();
    private final Map<String, GroupPlan> _groups = new LinkedHashMap<>();
    private final long _now;

    private GlftpdConverter(GlftpdSite site, long now) {
        _site = site;
        _now = now;
    }

    public static GlftpdPlan convert(GlftpdSite site) {
        return convert(site, System.currentTimeMillis());
    }

    static GlftpdPlan convert(GlftpdSite site, long now) {
        GlftpdConverter converter = new GlftpdConverter(site, now);
        converter._plan.getItems().addAll(site.problems);
        converter.groups();
        converter.users();
        converter._plan.getGroups().addAll(converter._groups.values());
        converter.configuration();
        return converter._plan;
    }

    private void item(Level level, String source, int line, String text) {
        _plan.getItems().add(new Item(level, source, line, text));
    }

    // ----- groups -----

    private static boolean reservedGroup(String name) {
        return name.equalsIgnoreCase("deleted") || name.equalsIgnoreCase("gadmin");
    }

    private void groups() {
        Set<String> names = new TreeSet<>(_site.groups.keySet());
        names.addAll(_site.groupFiles.keySet());
        for (String name : names) {
            GlftpdSite.GroupEntry entry = _site.groups.get(name);
            String source = "etc/group";
            int line = entry == null ? 0 : entry.line();
            if (reservedGroup(name)) {
                item(Level.NONE, source, line, "group " + name + " has a special meaning in DrFTPD, not imported");
                continue;
            }
            if (!NameValidator.isValid(name)) {
                item(Level.NONE, source, line, "group name " + name + " is not allowed by DrFTPD, not imported");
                continue;
            }
            GroupPlan group = new GroupPlan(name);
            _groups.put(name, group);
            item(Level.DIRECT, source, line, "group " + name);
            if (entry != null && !entry.description().isEmpty() && !entry.description().equals(name)) {
                item(Level.NONE, source, line, "description of " + name + " is not converted: "
                        + entry.description());
            }
            List<GlftpdSite.Line> lines = _site.groupFiles.get(name);
            if (lines != null) {
                for (GlftpdSite.Line l : lines) {
                    groupLine(group, l);
                }
            }
        }
    }

    private void groupLine(GroupPlan group, GlftpdSite.Line line) {
        String source = "ftp-data/groups/" + group.name;
        String[] words = line.text().split("\\s+");
        String key = words[0].toUpperCase(Locale.ROOT);
        if (key.equals("SLOTS") && words.length == 5) {
            Long slots = number(words[1]);
            Long leech = number(words[2]);
            if (slots != null && slots >= 0 && slots <= Integer.MAX_VALUE) {
                group.slots = slots.intValue();
            } else {
                item(Level.NONE, source, line.number(), "DrFTPD has no unlimited group slots (" + words[1]
                        + "), set them with SITE GRPCHANGE");
            }
            if (leech != null && leech >= 0 && leech <= Integer.MAX_VALUE) {
                group.leechSlots = leech.intValue();
            } else {
                item(Level.NONE, source, line.number(), "leech slots " + words[2] + " are not converted");
            }
            if (!words[3].equals("0") || !words[4].equals("0")) {
                item(Level.NONE, source, line.number(), "allotment slots are not converted: " + line.text());
            }
            return;
        }
        if ((key.equals("GROUPNFO") && words.length == 1) || (key.startsWith("SIMUL") && line.text().endsWith(" 0"))) {
            return; // empty, nothing to convert
        }
        item(Level.NONE, source, line.number(), "not converted: " + line.text());
    }

    // ----- users -----

    private void users() {
        Set<String> names = new TreeSet<>(_site.passwd.keySet());
        names.addAll(_site.userFiles.keySet());
        for (String name : names) {
            GlftpdSite.PasswdEntry passwd = _site.passwd.get(name);
            List<GlftpdSite.Line> file = _site.userFiles.get(name);
            if (file == null) {
                item(Level.NONE, "etc/passwd", passwd.line(), "user " + name + " has no userfile, not imported");
                continue;
            }
            String source = "ftp-data/users/" + name;
            if (passwd == null) {
                item(Level.NONE, source, 0, "user " + name + " has no line in etc/passwd, not imported");
                continue;
            }
            if (!NameValidator.isValid(name)) {
                item(Level.NONE, source, 0, "user name " + name + " is not allowed by DrFTPD, not imported");
                continue;
            }
            user(name, passwd, file, source);
        }
    }

    private static String[] words(GlftpdSite.Line line) {
        return line.text().split("\\s+");
    }

    /* Why the account must not exist in DrFTPD, null if nothing speaks against it */
    private String refusal(GlftpdSite.PasswdEntry passwd, List<GlftpdSite.Line> file) {
        String home = passwd.home().replaceAll("/+$", "");
        if (!home.isEmpty() && !home.equals(SITE_PATH)) {
            return "it is confined to " + passwd.home() + ", DrFTPD would show it the whole site (see privpath)";
        }
        for (GlftpdSite.Line line : file) {
            String[] words = words(line);
            String key = words[0].toUpperCase(Locale.ROOT);
            if (key.equals("FLAGS") && words.length > 1) {
                if (words[1].indexOf('6') >= 0) {
                    return "it is deleted (flag 6)";
                }
                if (words[1].indexOf('8') >= 0) {
                    return "it is an anonymous account (flag 8)";
                }
            }
            if (key.equals("EXPIRES") && words.length > 1) {
                Long expires = number(words[1]);
                if (expires == null) {
                    return "its expiry date can't be read";
                }
                if (expires > 0) {
                    return expires * 1000 < _now ? "it has expired"
                            : "it expires later, DrFTPD would not enforce that";
                }
            }
            if (key.equals("TIMEFRAME")
                    && !(words.length == 3 && words[1].equals("0") && words[2].equals("0"))) {
                return "it may only log in at certain hours, which DrFTPD can't express: " + line.text();
            }
            // TIME: logins, last login, time limit, time used today
            if (key.equals("TIME") && words.length > 3 && !words[3].equals("0")) {
                return "it has a daily time limit, which DrFTPD can't express: " + line.text();
            }
        }
        return null;
    }

    private void user(String name, GlftpdSite.PasswdEntry passwd, List<GlftpdSite.Line> file, String source) {
        String refusal = refusal(passwd, file);
        if (refusal != null) {
            item(Level.NONE, source, 0, "user " + name + " not imported: " + refusal);
            return;
        }
        UserPlan user = new UserPlan(name);
        String flags = "";
        String addedBy = null;
        Map<String, Boolean> member = new LinkedHashMap<>();
        for (GlftpdSite.Line line : file) {
            String[] words = words(line);
            String key = words[0].toUpperCase(Locale.ROOT);
            String rest = line.text().substring(words[0].length()).trim();
            int n = line.number();
            boolean converted = switch (key) {
                // the first line of some userfiles, a note
                case "USER" -> true;
                case "FLAGS" -> {
                    flags = rest;
                    yield true;
                }
                case "TAGLINE" -> {
                    user.tagline = rest;
                    yield true;
                }
                case "ADDEDBY" -> {
                    addedBy = rest;
                    yield true;
                }
                case "ADDED" -> {
                    Long added = number(rest);
                    if (added != null && added > 0) {
                        user.created = new Date(added * 1000);
                    }
                    yield added != null;
                }
                // accounts with a time restriction are refused above
                case "EXPIRES", "TIMEFRAME" -> true;
                case "DIR" -> rest.equals("/");
                case "HOMEDIR" -> rest.replaceAll("/+$", "").equals(SITE_PATH);
                case "GENERAL" -> general(user, words, source, n);
                case "LOGINS" -> logins(user, words, source, n);
                case "CREDITS" -> credits(user, words, source, n);
                case "RATIO" -> ratio(user, words, source, n);
                case "IP" -> mask(user, rest, source, n);
                case "GROUP" -> {
                    if (words.length >= 2) {
                        member.put(words[1], words.length > 2 && words[2].equals("1"));
                    }
                    yield words.length >= 2;
                }
                case "PRIVATE" -> {
                    if (words.length == 2) {
                        member.putIfAbsent(words[1], false);
                        item(Level.CHANGE, source, n, "private group " + words[1]
                                + " becomes a normal group, DrFTPD does not hide memberships");
                    }
                    yield words.length == 2;
                }
                default -> (STATISTICS.contains(key) || key.equals("TIME")) && rest.matches("[0 ]*");
            };
            if (!converted) {
                String why = STATISTICS.contains(key) || key.equals("TIME")
                        ? "statistics are not imported: " : "not converted: ";
                item(Level.NONE, source, n, why + line.text());
            }
        }
        flags(user, flags, source);
        memberships(user, passwd, member, flags.indexOf('2') >= 0, source);
        password(user, passwd);
        user.comment = "Imported from glftpd" + (addedBy == null ? "" : ", added by " + addedBy);
        if (user.masks.isEmpty()) {
            item(Level.CHANGE, source, 0, "user " + name + " has no IP mask and can't log in until one is added");
        }
        _plan.getUsers().add(user);
        item(Level.DIRECT, source, 0, "user " + name);
    }

    private static Long number(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /* GENERAL: WKLY_ALLOTMENT, IDLE_TIME, MAX_DLSPEED, MAX_ULSPEED */
    private boolean general(UserPlan user, String[] words, String source, int line) {
        if (words.length != 5) {
            return false;
        }
        Long idle = number(words[2]);
        if (idle != null && idle > 0 && idle <= Integer.MAX_VALUE) {
            user.idleTime = idle.intValue();
        } else if (idle == null || idle != -1) {
            item(Level.NONE, source, line, "idle time " + words[2] + " is not converted");
        }
        if (!words[1].matches("[0,]+")) {
            item(Level.NONE, source, line, "weekly allotment " + words[1] + " is not converted");
        }
        if (!words[3].equals("0") || !words[4].equals("0")) {
            item(Level.NONE, source, line, "speed limits " + words[3] + " " + words[4]
                    + " are not converted, see traffic.conf");
        }
        return true;
    }

    /* LOGINS: logins, logins from one IP, simultaneous downloads, simultaneous uploads */
    private boolean logins(UserPlan user, String[] words, String source, int line) {
        if (words.length != 5) {
            return false;
        }
        Integer[] value = new Integer[4];
        for (int i = 0; i < 4; i++) {
            Long number = number(words[i + 1]);
            if (number == null || number < -1 || number > Integer.MAX_VALUE) {
                return false;
            }
            // 0 is unlimited in DrFTPD, -1 is how glftpd writes unlimited
            value[i] = number < 0 ? 0 : number.intValue();
            // no simultaneous download or upload at all: DrFTPD refuses every transfer with -1
            if (i >= 2 && number == 0) {
                value[i] = -1;
            }
        }
        if (words[3].equals("0") || words[4].equals("0")) {
            item(Level.CHANGE, source, line, "no simultaneous transfers at all is max_sim -1 in DrFTPD: "
                    + words[3] + " down, " + words[4] + " up");
        }
        user.maxLogins = value[0];
        user.maxLoginsIp = value[1];
        user.maxSimDown = value[2];
        user.maxSimUp = value[3];
        return true;
    }

    /* KiB, one value per stat section, DEFAULT first */
    private boolean credits(UserPlan user, String[] words, String source, int line) {
        Long credits = words.length > 1 ? number(words[1]) : null;
        if (credits == null || credits > Long.MAX_VALUE / 1024 || credits < Long.MIN_VALUE / 1024) {
            return false;
        }
        user.credits = credits * 1024;
        for (int i = 2; i < words.length; i++) {
            if (!words[i].equals("0")) {
                item(Level.NONE, source, line, "credits of other stat sections are not converted: " + words[i]
                        + " KiB");
            }
        }
        return true;
    }

    private boolean ratio(UserPlan user, String[] words, String source, int line) {
        Long ratio = words.length > 1 ? number(words[1]) : null;
        if (ratio == null || ratio < 0 || ratio > 1000) {
            return false;
        }
        user.ratio = ratio.floatValue();
        for (int i = 2; i < words.length; i++) {
            // -1 = the ratio of the DEFAULT section
            if (!words[i].equals("-1")) {
                item(Level.NONE, source, line, "ratio of another stat section is not converted: " + words[i]);
            }
        }
        return true;
    }

    private boolean mask(UserPlan user, String mask, String source, int line) {
        if (mask.isEmpty() || mask.contains(" ")) {
            return false;
        }
        new HostMask(mask);
        if (!user.masks.contains(mask)) {
            user.masks.add(mask);
        }
        if (mask.equals("*@*") || mask.equals("*")) {
            item(Level.CHANGE, source, line, "IP mask " + mask + " allows any address");
        }
        return true;
    }

    private void flags(UserPlan user, String flags, String source) {
        for (char flag : flags.toCharArray()) {
            switch (flag) {
                case '1' -> item(Level.CHANGE, source, 0, "flag 1 (siteop): member of the group siteop");
                case '4' -> item(Level.CHANGE, source, 0, "flag 4 (exempt): member of the group exempt");
                // gadmin comes from the GROUP lines, colour is a matter of the client
                case '2', '5', ' ' -> {
                }
                default -> item(Level.NONE, source, 0, "flag " + flag
                        + " is not converted, give the right to a group in the permissions");
            }
        }
        if (flags.indexOf('1') >= 0) {
            user.groups.add("siteop");
        }
        if (flags.indexOf('4') >= 0) {
            user.groups.add("exempt");
        }
    }

    private void memberships(UserPlan user, GlftpdSite.PasswdEntry passwd, Map<String, Boolean> member,
                             boolean gadmin, String source) {
        String primary = null;
        String first = null;
        for (Map.Entry<String, Boolean> membership : member.entrySet()) {
            String group = membership.getKey();
            // siteop and exempt are rights in DrFTPD: only the flags of glftpd give them
            if (reservedGroup(group) || group.equalsIgnoreCase("siteop") || group.equalsIgnoreCase("exempt")) {
                if (!user.groups.contains(group)) {
                    item(Level.NONE, source, 0, "membership of " + group
                            + " is not converted, the name is a right in DrFTPD and the flag is missing");
                    continue;
                }
            } else if (!group.equals(NO_GROUP)) {
                if (!NameValidator.isValid(group)) {
                    item(Level.NONE, source, 0, "membership of " + group + " is not converted, invalid name");
                    continue;
                }
                _groups.computeIfAbsent(group, GroupPlan::new);
            }
            if (!user.groups.contains(group)) {
                user.groups.add(group);
            }
            // glftpd only lets a user with flag 2 act as the admin of its groups
            if (membership.getValue()) {
                if (gadmin) {
                    user.adminOf.add(group);
                } else {
                    item(Level.NONE, source, 0, "not made group admin of " + group + ", flag 2 is missing");
                }
            }
            if (first == null) {
                first = group;
            }
            GlftpdSite.GroupEntry entry = _site.groups.get(group);
            if (primary == null && entry != null && entry.gid() == passwd.gid()) {
                primary = group;
            }
        }
        user.primaryGroup = primary != null ? primary : first != null ? first : NO_GROUP;
        if (!user.groups.contains(user.primaryGroup)) {
            user.groups.add(user.primaryGroup);
        }
        // siteop and exempt may be used by glftpd users only through their flags
        for (String group : user.groups) {
            if (!group.equals(NO_GROUP)) {
                _groups.computeIfAbsent(group, GroupPlan::new);
            }
        }
    }

    private void password(UserPlan user, GlftpdSite.PasswdEntry passwd) {
        if (PASSWORD_HASH.matcher(passwd.hash()).matches()) {
            user.passwordHash = passwd.hash();
            item(Level.DIRECT, "etc/passwd", passwd.line(), "password of " + user.name
                    + ": glftpd hash, supported");
        } else {
            item(Level.NONE, "etc/passwd", passwd.line(), "password of " + user.name
                    + ": not a glftpd hash, a new one has to be set (SITE CHPASS)");
        }
    }

    // ----- glftpd.conf -----

    private void configuration() {
        _plan.getPermissions().add("# Converted from glftpd.conf. DrFTPD does not read this file: check every line,");
        _plan.getPermissions().add("# then copy what you want into config/perms.conf. The first matching line wins,");
        _plan.getPermissions().add("# so put these before the '* *' lines of perms.conf.");
        for (GlftpdSite.Line line : _site.conf) {
            configurationLine(line);
        }
    }

    private void configurationLine(GlftpdSite.Line line) {
        String[] words = words(line);
        String key = words[0].toLowerCase(Locale.ROOT);
        String source = "glftpd.conf";
        int n = line.number();
        if (RIGHTS.contains(key) || key.equals("privpath")) {
            permission(line, key, words);
            return;
        }
        String change = switch (key) {
            case "max_users" -> {
                if (words.length == 3 && words[1].matches("\\d+") && words[2].matches("\\d+")) {
                    permissionLine(line, "max_users " + words[1] + " " + words[2]);
                    yield "max_users is in the permission file";
                }
                yield "set max_users in perms.conf";
            }
            case "pasv_ports" -> "passive transfers are served by the slaves: slave.portfrom and slave.portto in slave.conf";
            case "pasv_addr" -> "set per slave: SITE SLAVE <name> SET pasv_addr";
            case "stat_section" -> "sections are defined in sections.conf";
            case "creditcheck", "creditloss" -> "perms.conf has creditcheck and creditloss, with another syntax";
            case "privgroup" -> "private groups become normal groups";
            case "speed_limit" -> "speeds are set in traffic.conf";
            case "dupe_check" -> "the dupecheck plugin";
            case "userrejectsecure", "userrejectinsecure", "denydiruncrypted", "denydatauncrypted" ->
                    "perms.conf has " + key;
            case "noretrieve", "path-filter" -> "perms.conf has name filters (uploadex, makedirex)";
            default -> null;
        };
        if (change != null) {
            item(Level.CHANGE, source, n, key + ": " + change);
        } else if (key.equals("cscript") || key.equals("pre_check") || key.equals("post_check")
                || key.equals("site_cmd")) {
            script(key, words, n);
        } else if (key.equals("rootpath") || key.equals("datapath") || key.equals("pwd_path")
                || key.equals("grp_path")) {
            item(Level.NONE, source, n, key + ": not needed by DrFTPD");
        } else {
            item(Level.NONE, source, n, "no equivalent: " + line.text());
        }
    }

    /* Scripts are named, never read: cscript <cmd> <pre|post> <path>, site_cmd <name> <type> <path> */
    private void script(String key, String[] words, int line) {
        int index = key.equals("cscript") || key.equals("site_cmd") ? 3 : 1;
        if (words.length <= index) {
            item(Level.NONE, "glftpd.conf", line, key + ": not converted");
            return;
        }
        String path = words[index];
        String file = path.substring(path.lastIndexOf('/') + 1);
        String lower = file.toLowerCase(Locale.ROOT);
        for (String[] script : SCRIPTS) {
            if (lower.contains(script[0])) {
                item(Level.CHANGE, "glftpd.conf", line, "script " + file + ": see " + script[1]);
                return;
            }
        }
        item(Level.NONE, "glftpd.conf", line, "script " + file + ": no known replacement");
    }

    private void permissionLine(GlftpdSite.Line line, String converted) {
        _plan.getPermissions().add("");
        _plan.getPermissions().add("# glftpd.conf line " + line.number() + ": " + line.text());
        _plan.getPermissions().add(converted);
    }

    /* <function> <path> <permission...> */
    private void permission(GlftpdSite.Line line, String key, String[] words) {
        String path = words.length > 2 ? path(words[1], key.equals("privpath")) : null;
        List<String> who = new ArrayList<>();
        String problem = path == null ? "the path can't be converted" : null;
        for (int i = 2; i < words.length && problem == null; i++) {
            String token = token(words[i]);
            if (token == null) {
                // a part of a rule left out could allow more than the rule, so the rule is left out
                problem = "'" + words[i] + "' has no equivalent";
            } else {
                who.add(token);
            }
        }
        if (problem != null) {
            _plan.getPermissions().add("");
            _plan.getPermissions().add("# NOT CONVERTED, glftpd.conf line " + line.number() + " (" + problem
                    + "). Lines below may now apply to these paths:");
            _plan.getPermissions().add("# " + line.text());
            item(Level.NONE, "glftpd.conf", line.number(), key + " not converted, " + problem + ": " + line.text());
            return;
        }
        permissionLine(line, key + " " + path + " " + String.join(" ", who));
        item(Level.CHANGE, "glftpd.conf", line.number(), key + " is in the permission file");
    }

    /* The paths of glftpd start at its rootpath, the site is /site */
    private static String path(String glftpd, boolean privpath) {
        if (glftpd.equals("*")) {
            return privpath ? null : "*";
        }
        // DrFTPD only knows '*'
        if (glftpd.contains("?") || glftpd.contains("[")) {
            return null;
        }
        if (glftpd.equals(SITE_PATH + "*") || glftpd.equals(SITE_PATH + "/*")) {
            return "*";
        }
        if (!glftpd.startsWith(SITE_PATH + "/")) {
            return null;
        }
        String path = glftpd.substring(SITE_PATH.length());
        if (privpath) {
            // privpath of glftpd names a directory, everything below it is hidden with it
            if (path.contains("*") || path.equals("/")) {
                return null;
            }
            return (path.endsWith("/") ? path : path + "/") + "*";
        }
        return path;
    }

    private String token(String glftpd) {
        String not = glftpd.startsWith("!") ? "!" : "";
        String value = glftpd.substring(not.length());
        if (value.equals("*")) {
            return not + "*";
        }
        if (value.equals("1")) {
            return not + "=siteop";
        }
        if (value.length() > 1 && value.charAt(0) == '-' && NameValidator.isValid(value.substring(1))) {
            return not + value;
        }
        if (value.length() > 1 && value.charAt(0) == '=') {
            String group = value.substring(1);
            // siteop and exempt only get the users who have the flag
            if (NameValidator.isValid(group) && !reservedGroup(group) && !group.equalsIgnoreCase("siteop")
                    && !group.equalsIgnoreCase("exempt")) {
                return not + value;
            }
        }
        return null;
    }
}
