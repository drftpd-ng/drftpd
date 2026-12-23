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
package org.drftpd.trial.master.types.toptrial;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class TopTrialPercentTest {

    @Test
    public void zeroQuotaDoesNotDivideByZero() {
        // quota is 0 with the default config (min <= 0, percent 0)
        assertEquals("-", TopTrial.percentAbove(5000, 0));
        assertEquals("-", TopTrial.percentMissing(-5000, 0));
        assertEquals("-", TopTrial.percentComplete(-5000, 0));
    }

    @Test
    public void percentagesWithAQuotaAreUnchanged() {
        // 1500 uploaded against a quota of 1000: 150% of the quota
        assertEquals("150%", TopTrial.percentAbove(1500, 1000));
        // 250 of 1000 missing: 25% missing, 75% complete
        assertEquals("25%", TopTrial.percentMissing(250, 1000));
        assertEquals("75%", TopTrial.percentComplete(250, 1000));
    }
}
