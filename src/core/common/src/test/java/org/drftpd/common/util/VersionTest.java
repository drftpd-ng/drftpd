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
package org.drftpd.common.util;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class VersionTest {

    private static Properties props(String version, String commit) {
        Properties p = new Properties();
        if (version != null) {
            p.setProperty("version", version);
        }
        if (commit != null) {
            p.setProperty("commit", commit);
        }
        return p;
    }

    @Test
    void displayWithCommit() {
        Version v = Version.from(props("4.0.12-SNAPSHOT", "87d6ba0"));
        assertEquals("4.0.12-SNAPSHOT", v.version());
        assertEquals("87d6ba0", v.commit());
        assertEquals("DrFTPD 4.0.12-SNAPSHOT (87d6ba0)", v.display());
        assertEquals("4.0.12-SNAPSHOT (87d6ba0)", v.fullVersion());
    }

    @Test
    void displayWithoutCommit() {
        Version v = Version.from(props("4.0.12-SNAPSHOT", ""));
        assertEquals("", v.commit());
        assertEquals("DrFTPD 4.0.12-SNAPSHOT", v.display());
    }

    @Test
    void commitKeyAbsent() {
        assertEquals("DrFTPD 4.0.12", Version.from(props("4.0.12", null)).display());
    }

    @Test
    void unresolvedPlaceholderCommitIsIgnored() {
        // Maven leaves the placeholder when git-commit-id could not read a repository (tarball build)
        Version v = Version.from(props("4.0.12-beta2", "${git.commit.id.abbrev}"));
        assertEquals("", v.commit());
        assertEquals("DrFTPD 4.0.12-beta2", v.display());
    }

    @Test
    void unresolvedVersionIsUnknown() {
        Version v = Version.from(props("${project.version}", "${git.commit.id.abbrev}"));
        assertEquals("unknown", v.version());
        assertEquals("DrFTPD unknown", v.display());
    }

    @Test
    void missingPropertiesFallBack() {
        Version v = Version.from(new Properties());
        assertEquals("unknown", v.version());
        assertEquals("", v.commit());
        assertEquals("DrFTPD unknown", v.display());
    }

    @Test
    void valuesAreTrimmed() {
        assertEquals("DrFTPD 1.2.3 (abc1234)", Version.from(props(" 1.2.3 ", " abc1234\t")).display());
    }

    @Test
    void expandPlaceholder() {
        assertEquals(Version.getDisplay() + " https://example.org", Version.expandPlaceholder("${version} https://example.org"));
        assertEquals("DrFTPD 4.0.11 https://example.org", Version.expandPlaceholder("DrFTPD 4.0.11 https://example.org"));
    }

    @Test
    void buildResourceIsFilteredAndConsistent() {
        // Only meaningful in a Maven build (surefire sets basedir): an IDE that runs the test without
        // resource filtering sees the raw ${...} placeholders in version.properties
        assumeTrue(System.getProperty("basedir") != null, "not run by Maven, version.properties may not be filtered");
        // version.properties is filtered at build time: the real version must be resolved
        assertNotEquals("unknown", Version.getVersion());
        assertFalse(Version.getVersion().contains("${"));
        assertFalse(Version.getCommit().contains("${"));
        assertTrue(Version.getDisplay().startsWith("DrFTPD " + Version.getVersion()));
        assertTrue(Version.getDisplay().endsWith(Version.getFullVersion()));
    }
}
