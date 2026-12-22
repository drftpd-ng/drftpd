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
package org.drftpd.request.master;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins what SITE REQFILLED does today with an .sfv file that is not finished (being uploaded, empty or
 * without a transfer time): it blocks the fill as SFV_PENDING until a siteop overrides.
 */
public class RequestFillSfvPendingCharacterizationTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;
    private static final String DIR = "/REQUESTS/REQUEST-by.bob-x";

    private static RequestFill.Dir pendingDir() {
        return new RequestFill.Dir() {
            @Override
            public RequestFill.SfvCount sfv() throws RequestFill.SfvPendingException {
                throw new RequestFill.SfvPendingException(DIR + "/a.sfv");
            }

            @Override
            public Collection<RequestFill.Dir> children() {
                return List.of();
            }

            @Override
            public String path() {
                return DIR;
            }
        };
    }

    private static RequestFill.Decision decide(boolean override) {
        List<RequestFill.CountedFile> files = List.of(new RequestFill.CountedFile(DIR + "/a.rar", "carol", MIN));
        return RequestFill.decide(files, () -> RequestFill.completeness(pendingDir()), MIN, override, n -> true);
    }

    @Test
    public void pendingSfvBlocksTheFill() {
        RequestFill.Decision d = decide(false);
        assertEquals(RequestFill.Status.SFV_PENDING, d.status());
        assertEquals(RequestFill.SfvState.PENDING, d.completeness().state());
        assertEquals(DIR, d.completeness().dir());
        assertEquals(List.of(), d.completeness().ignored());
    }

    @Test
    public void overrideFillsDespiteAPendingSfv() {
        RequestFill.Decision d = decide(true);
        assertEquals(RequestFill.Status.ALLOWED, d.status());
        assertEquals(List.of("carol"), d.credited());
    }
}
