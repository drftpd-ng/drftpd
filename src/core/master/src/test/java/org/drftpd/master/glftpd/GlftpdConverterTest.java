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

import org.drftpd.master.glftpd.GlftpdPlan.Level;
import org.drftpd.master.glftpd.GlftpdPlan.UserPlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With the sample files of src/test/resources/glftpd-sample, written for these tests. */
class GlftpdConverterTest {

    static final Path SAMPLE = Path.of("src/test/resources/glftpd-sample");

    @TempDir
    Path dir;

    static GlftpdPlan plan() throws Exception {
        return GlftpdConverter.convert(GlftpdSite.load(SAMPLE.resolve("glftpd.conf"), SAMPLE));
    }

    private static UserPlan user(GlftpdPlan plan, String name) {
        return plan.getUsers().stream().filter(u -> u.getName().equals(name)).findFirst().orElse(null);
    }

    private static String report(GlftpdPlan plan, Level level) {
        return plan.getItems().stream().filter(i -> i.level() == level).map(GlftpdPlan.Item::toLine)
                .collect(Collectors.joining("\n"));
    }

    private static void assertLine(String report, String... parts) {
        assertTrue(report.lines().anyMatch(line -> List.of(parts).stream().allMatch(line::contains)),
                String.join(" ", parts) + " not in:\n" + report);
    }

    @Test
    void onlyTheAccountsWhichMayLogInBecomeUsers() throws Exception {
        GlftpdPlan plan = plan();
        assertEquals(List.of("alice", "bob", "carol"), plan.getUsers().stream().map(UserPlan::getName).toList());
        String none = report(plan, Level.NONE);
        assertLine(none, "dave", "deleted");
        assertLine(none, "erin", "confined to /site/erin");
        assertLine(none, "ghost", "no userfile");
        assertLine(none, "nopasswd", "no line in etc/passwd");
        assertLine(none, "etc/passwd:7", "not a passwd line");
    }

    @Test
    void aUserIsConverted() throws Exception {
        UserPlan alice = user(plan(), "alice");
        assertEquals(5000L * 1024, alice.getCredits());
        assertEquals(3f, alice.getRatio());
        assertEquals("Head of the site", alice.getTagline());
        assertEquals("Imported from glftpd, added by System", alice.getComment());
        assertEquals(1000000000000L, alice.getCreated().getTime());
        assertEquals(3, alice.getMaxLogins());
        assertEquals(2, alice.getMaxLoginsIp());
        assertEquals(0, alice.getMaxSimDown());
        assertEquals(4, alice.getMaxSimUp());
        assertNull(alice.getIdleTime());
        assertEquals("STAFF", alice.getPrimaryGroup());
        assertEquals(List.of("siteop", "exempt", "STAFF", "VIP"), alice.getGroups());
        assertEquals(List.of("STAFF"), alice.getAdminOf());
        assertEquals(List.of("*@127.0.0.1", "ident@10.1.*", "*@*"), alice.getMasks());
        assertTrue(alice.getPasswordHash().startsWith("$0a1b2c3d$"));
    }

    @Test
    void aGroupNameDoesNotGiveSiteop() throws Exception {
        GlftpdPlan plan = plan();
        UserPlan bob = user(plan, "bob");
        assertFalse(bob.getGroups().contains("siteop"));
        assertEquals("iND", bob.getPrimaryGroup());
        assertEquals(0f, bob.getRatio());
        assertLine(report(plan, Level.NONE), "users/bob", "membership of siteop");
        assertNull(user(plan, "carol").getPasswordHash());
        assertLine(report(plan, Level.NONE), "carol", "new one has to be set");
    }

    @Test
    void everyLineWhichCannotBeConvertedIsReported() throws Exception {
        String none = report(plan(), Level.NONE);
        assertLine(none, "users/alice:13", "statistics", "ALLUP 10 2000 30");
        assertLine(none, "users/alice", "TIME 1 923341886 0 0");
        assertLine(none, "users/alice", "SLOTS -1 -1");
        assertLine(none, "users/alice", "MYSTERY value");
        assertLine(none, "users/alice", "200 KiB");
        assertLine(none, "users/alice", "ratio of another stat section", "1");
        assertLine(none, "users/alice", "flag 3");
        assertLine(none, "users/alice", "flag 7");
        assertLine(none, "groups/STAFF", "GROUPNFO The staff");
        assertLine(none, "groups/STAFF", "SIMULT 3");
        assertLine(none, "groups/STAFF", "unlimited group slots");
        assertLine(none, "glftpd.conf:20", "dirloglimit");
        assertLine(none, "glftpd.conf", "wall.sh", "no known replacement");
        assertLine(none, "glftpd.conf:10", "no equivalent", "nuke");
        String change = report(plan(), Level.CHANGE);
        assertLine(change, "zipscript-c", "zipscript plugin");
        assertLine(change, "tur-autonuke.sh", "autonuke plugin");
        assertLine(change, "pasv_ports", "slave.conf");
        assertLine(change, "allows any address");
    }

    @Test
    void theRulesOfTheConfigurationBecomeAPermissionFile() throws Exception {
        List<String> lines = plan().getPermissions();
        List<String> rules = lines.stream().filter(l -> !l.startsWith("#") && !l.isEmpty()).toList();
        assertEquals(List.of("upload /incoming/* !-bob =STAFF *", "download * *", "delete * =siteop =STAFF",
                "privpath /staff/* =siteop =STAFF", "max_users 30 5"), rules);
        String text = String.join("\n", lines);
        // the rules which can't be converted are left out as a whole, and marked
        assertTrue(text.contains("# makedir          /site/secret/*") || text.contains("# makedir"), text);
        assertTrue(text.contains("'!8' has no equivalent"), text);
        assertTrue(text.contains("the path can't be converted"), text);
    }

    @Test
    void theReportNeverShowsAHash() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(0, GlftpdCheck.run(new String[]{SAMPLE.resolve("glftpd.conf").toString()},
                new PrintStream(out, true), new PrintStream(err, true)));
        String printed = out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
        assertTrue(printed.contains("3 users and"), printed);
        assertFalse(printed.contains("0a1b2c3d"), printed);
        assertFalse(printed.contains("deadbeef"), printed);
    }

    @Test
    void usageAndMissingFile() {
        PrintStream sink = new PrintStream(new ByteArrayOutputStream());
        assertEquals(2, GlftpdCheck.run(new String[0], sink, sink));
        assertEquals(1, GlftpdCheck.run(new String[]{dir.resolve("none").toString()}, sink, sink));
    }

    @Test
    void nothingOutsideOfTheGivenDirectoryIsRead() throws Exception {
        Files.writeString(dir.resolve("glftpd.conf"), "datapath /../../elsewhere\npwd_path /../passwd\n");
        GlftpdPlan plan = GlftpdConverter.convert(GlftpdSite.load(dir.resolve("glftpd.conf"), dir));
        assertLine(report(plan, Level.NONE), "../passwd", "outside");
        assertLine(report(plan, Level.NONE), "../../elsewhere", "outside");
        assertTrue(plan.getUsers().isEmpty());
    }

    @Test
    void anAccountWithATimeRestrictionIsNotImported() throws Exception {
        write("old", "EXPIRES 1000\n");
        write("later", "EXPIRES 3000\n");
        write("hours", "TIMEFRAME 8 17\n");
        write("limited", "TIME 1 2 60 0\n");
        write("free", "EXPIRES 0\nTIMEFRAME 0 0\nTIME 1 2 0 0\n");
        GlftpdPlan plan = convert();
        assertEquals(List.of("free"), plan.getUsers().stream().map(UserPlan::getName).toList());
        String none = report(plan, Level.NONE);
        assertLine(none, "old", "expired");
        assertLine(none, "later", "expires later");
        assertLine(none, "hours", "certain hours", "TIMEFRAME 8 17");
        assertLine(none, "limited", "daily time limit");
    }

    @Test
    void noSimultaneousTransferDoesNotBecomeUnlimited() throws Exception {
        write("none", "LOGINS 2 0 0 0\n");
        write("any", "LOGINS 2 0 -1 -1\n");
        GlftpdPlan plan = convert();
        assertEquals(-1, user(plan, "none").getMaxSimDown());
        assertEquals(-1, user(plan, "none").getMaxSimUp());
        assertEquals(0, user(plan, "any").getMaxSimDown());
        assertEquals(0, user(plan, "any").getMaxSimUp());
    }

    @Test
    void groupAdminNeedsFlagTwo() throws Exception {
        write("plain", "FLAGS 3\nGROUP iND 1\n");
        write("gadmin", "FLAGS 23\nGROUP iND 1\n");
        GlftpdPlan plan = convert();
        assertEquals(List.of(), user(plan, "plain").getAdminOf());
        assertEquals(List.of("iND"), user(plan, "gadmin").getAdminOf());
        assertLine(report(plan, Level.NONE), "plain", "flag 2 is missing");
    }

    /* a user of its own in the temporary directory, expired means before 2,000,000 ms */
    private void write(String name, String userfile) throws Exception {
        Files.createDirectories(dir.resolve("etc"));
        Files.createDirectories(dir.resolve("ftp-data/users"));
        Files.writeString(dir.resolve("glftpd.conf"), "");
        Files.writeString(dir.resolve("etc/passwd"), name + ":*:1:100:01-01-01:/site:x\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        Files.writeString(dir.resolve("ftp-data/users").resolve(name), userfile);
    }

    private GlftpdPlan convert() throws Exception {
        return GlftpdConverter.convert(GlftpdSite.load(dir.resolve("glftpd.conf"), dir), 2_000_000L);
    }

}
