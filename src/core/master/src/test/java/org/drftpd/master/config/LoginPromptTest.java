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
package org.drftpd.master.config;

import org.drftpd.common.util.Version;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The {@code ${version}} placeholder of login_prompt is replaced by the running version.
 */
class LoginPromptTest {

    @Test
    void placeholderIsReplaced() {
        assertEquals(Version.getDisplay() + " https://github.com/drftpd-ng/drftpd",
                Version.expandPlaceholder("${version} https://github.com/drftpd-ng/drftpd"));
    }

    @Test
    void placeholderCanBeEmbedded() {
        assertEquals("Welcome to " + Version.getDisplay() + "!",
                Version.expandPlaceholder("Welcome to ${version}!"));
    }

    @Test
    void literalTextIsUnchanged() {
        String literal = "DrFTPD 4.0.11 https://github.com/drftpd-ng/drftpd";
        assertEquals(literal, Version.expandPlaceholder(literal));
        assertEquals("", Version.expandPlaceholder(""));
    }

    @Test
    void permsConfDistUsesPlaceholder() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/master/config/perms.conf.dist")) {
            assertNotNull(in);
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            String line = content.lines()
                    .filter(l -> l.startsWith("login_prompt "))
                    .findFirst().orElseThrow();
            assertEquals("login_prompt ${version} https://github.com/drftpd-ng/drftpd", line);
        }
    }
}
