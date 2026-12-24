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
package org.drftpd.master.sections.conf;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pins what an admin sees of the <tt>x.dated</tt> patterns: the directory names (year boundaries, week
 * numbers, DST days, SimpleDateFormat only letters) and the detected roll over period.
 */
public class DatedSectionPinningTest {

    private static final List<String> INSTANTS = List.of(
            "2020-12-31T12:00:00Z", "2021-01-01T12:00:00Z", "2024-12-29T12:00:00Z", "2024-12-30T12:00:00Z",
            "2026-03-29T00:30:00Z", "2026-03-29T01:30:00Z", "2026-12-31T23:30:00Z", "2027-01-03T12:00:00Z");

    private static <T> T withDefaultZone(String zone, java.util.function.Supplier<T> s) {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            return s.get();
        } finally {
            TimeZone.setDefault(saved);
        }
    }

    private static String names(String pattern, String localeTag, boolean european) {
        return withDefaultZone("Europe/Paris", () -> {
            var format = DatedSection.createDateFormat(pattern, Locale.forLanguageTag(localeTag), european);
            List<String> names = new ArrayList<>();
            for (String instant : INSTANTS) {
                names.add(format.format(Date.from(Instant.parse(instant))));
            }
            return String.join("|", names);
        });
    }

    private static int period(String pattern, String localeTag, boolean european) {
        return DatedSection.computeCheckPeriod(
                DatedSection.createDateFormat(pattern, Locale.forLanguageTag(localeTag), european));
    }

    @Test
    public void directoryNames() {
        List<String> out = new ArrayList<>();
        for (String pattern : new String[]{"yyyy-MM-dd", "MMdd", "yy/MM/dd", "yyyy/MMdd", "YYYY-ww", "yyyy-ww",
                "yyyy-'W'w", "yyyy-DDD", "yyyy-MM-dd-HH", "yyyy-MM-dd-a", "yyyy-MMM-EEE", "yyyy-u", "LLLL-yy-k",
                "yyyy-MM-W-F", "yyyyMMdd-z-Z"}) {
            for (String locale : new String[]{"en-US", "fr-FR", "th-TH"}) {
                for (boolean european : new boolean[]{false, true}) {
                    out.add(pattern + " " + locale + " " + european + " " + names(pattern, locale, european));
                }
            }
        }
        assertEquals("""
                yyyy-MM-dd en-US false 2020-12-31|2021-01-01|2024-12-29|2024-12-30|2026-03-29|2026-03-29|2027-01-01|2027-01-03
                yyyy-MM-dd en-US true 2020-12-31|2021-01-01|2024-12-29|2024-12-30|2026-03-29|2026-03-29|2027-01-01|2027-01-03
                yyyy-MM-dd fr-FR false 2020-12-31|2021-01-01|2024-12-29|2024-12-30|2026-03-29|2026-03-29|2027-01-01|2027-01-03
                yyyy-MM-dd fr-FR true 2020-12-31|2021-01-01|2024-12-29|2024-12-30|2026-03-29|2026-03-29|2027-01-01|2027-01-03
                yyyy-MM-dd th-TH false 2563-12-31|2564-01-01|2567-12-29|2567-12-30|2569-03-29|2569-03-29|2570-01-01|2570-01-03
                yyyy-MM-dd th-TH true 2563-12-31|2564-01-01|2567-12-29|2567-12-30|2569-03-29|2569-03-29|2570-01-01|2570-01-03
                MMdd en-US false 1231|0101|1229|1230|0329|0329|0101|0103
                MMdd en-US true 1231|0101|1229|1230|0329|0329|0101|0103
                MMdd fr-FR false 1231|0101|1229|1230|0329|0329|0101|0103
                MMdd fr-FR true 1231|0101|1229|1230|0329|0329|0101|0103
                MMdd th-TH false 1231|0101|1229|1230|0329|0329|0101|0103
                MMdd th-TH true 1231|0101|1229|1230|0329|0329|0101|0103
                yy/MM/dd en-US false 20/12/31|21/01/01|24/12/29|24/12/30|26/03/29|26/03/29|27/01/01|27/01/03
                yy/MM/dd en-US true 20/12/31|21/01/01|24/12/29|24/12/30|26/03/29|26/03/29|27/01/01|27/01/03
                yy/MM/dd fr-FR false 20/12/31|21/01/01|24/12/29|24/12/30|26/03/29|26/03/29|27/01/01|27/01/03
                yy/MM/dd fr-FR true 20/12/31|21/01/01|24/12/29|24/12/30|26/03/29|26/03/29|27/01/01|27/01/03
                yy/MM/dd th-TH false 63/12/31|64/01/01|67/12/29|67/12/30|69/03/29|69/03/29|70/01/01|70/01/03
                yy/MM/dd th-TH true 63/12/31|64/01/01|67/12/29|67/12/30|69/03/29|69/03/29|70/01/01|70/01/03
                yyyy/MMdd en-US false 2020/1231|2021/0101|2024/1229|2024/1230|2026/0329|2026/0329|2027/0101|2027/0103
                yyyy/MMdd en-US true 2020/1231|2021/0101|2024/1229|2024/1230|2026/0329|2026/0329|2027/0101|2027/0103
                yyyy/MMdd fr-FR false 2020/1231|2021/0101|2024/1229|2024/1230|2026/0329|2026/0329|2027/0101|2027/0103
                yyyy/MMdd fr-FR true 2020/1231|2021/0101|2024/1229|2024/1230|2026/0329|2026/0329|2027/0101|2027/0103
                yyyy/MMdd th-TH false 2563/1231|2564/0101|2567/1229|2567/1230|2569/0329|2569/0329|2570/0101|2570/0103
                yyyy/MMdd th-TH true 2563/1231|2564/0101|2567/1229|2567/1230|2569/0329|2569/0329|2570/0101|2570/0103
                YYYY-ww en-US false 2021-01|2021-01|2025-01|2025-01|2026-14|2026-14|2027-01|2027-02
                YYYY-ww en-US true 2020-53|2020-53|2024-52|2025-01|2026-13|2026-13|2026-53|2026-53
                YYYY-ww fr-FR false 2020-53|2020-53|2024-52|2025-01|2026-13|2026-13|2026-53|2026-53
                YYYY-ww fr-FR true 2020-53|2020-53|2024-52|2025-01|2026-13|2026-13|2026-53|2026-53
                YYYY-ww th-TH false 2564-01|2564-01|2568-01|2568-01|2569-14|2569-14|2570-01|2570-02
                YYYY-ww th-TH true 2563-53|2563-53|2567-52|2568-01|2569-13|2569-13|2569-53|2569-53
                yyyy-ww en-US false 2020-01|2021-01|2024-01|2024-01|2026-14|2026-14|2027-01|2027-02
                yyyy-ww en-US true 2020-53|2021-53|2024-52|2024-01|2026-13|2026-13|2027-53|2027-53
                yyyy-ww fr-FR false 2020-53|2021-53|2024-52|2024-01|2026-13|2026-13|2027-53|2027-53
                yyyy-ww fr-FR true 2020-53|2021-53|2024-52|2024-01|2026-13|2026-13|2027-53|2027-53
                yyyy-ww th-TH false 2563-01|2564-01|2567-01|2567-01|2569-14|2569-14|2570-01|2570-02
                yyyy-ww th-TH true 2563-53|2564-53|2567-52|2567-01|2569-13|2569-13|2570-53|2570-53
                yyyy-'W'w en-US false 2020-W1|2021-W1|2024-W1|2024-W1|2026-W14|2026-W14|2027-W1|2027-W2
                yyyy-'W'w en-US true 2020-W53|2021-W53|2024-W52|2024-W1|2026-W13|2026-W13|2027-W53|2027-W53
                yyyy-'W'w fr-FR false 2020-W53|2021-W53|2024-W52|2024-W1|2026-W13|2026-W13|2027-W53|2027-W53
                yyyy-'W'w fr-FR true 2020-W53|2021-W53|2024-W52|2024-W1|2026-W13|2026-W13|2027-W53|2027-W53
                yyyy-'W'w th-TH false 2563-W1|2564-W1|2567-W1|2567-W1|2569-W14|2569-W14|2570-W1|2570-W2
                yyyy-'W'w th-TH true 2563-W53|2564-W53|2567-W52|2567-W1|2569-W13|2569-W13|2570-W53|2570-W53
                yyyy-DDD en-US false 2020-366|2021-001|2024-364|2024-365|2026-088|2026-088|2027-001|2027-003
                yyyy-DDD en-US true 2020-366|2021-001|2024-364|2024-365|2026-088|2026-088|2027-001|2027-003
                yyyy-DDD fr-FR false 2020-366|2021-001|2024-364|2024-365|2026-088|2026-088|2027-001|2027-003
                yyyy-DDD fr-FR true 2020-366|2021-001|2024-364|2024-365|2026-088|2026-088|2027-001|2027-003
                yyyy-DDD th-TH false 2563-366|2564-001|2567-364|2567-365|2569-088|2569-088|2570-001|2570-003
                yyyy-DDD th-TH true 2563-366|2564-001|2567-364|2567-365|2569-088|2569-088|2570-001|2570-003
                yyyy-MM-dd-HH en-US false 2020-12-31-13|2021-01-01-13|2024-12-29-13|2024-12-30-13|2026-03-29-01|2026-03-29-03|2027-01-01-00|2027-01-03-13
                yyyy-MM-dd-HH en-US true 2020-12-31-13|2021-01-01-13|2024-12-29-13|2024-12-30-13|2026-03-29-01|2026-03-29-03|2027-01-01-00|2027-01-03-13
                yyyy-MM-dd-HH fr-FR false 2020-12-31-13|2021-01-01-13|2024-12-29-13|2024-12-30-13|2026-03-29-01|2026-03-29-03|2027-01-01-00|2027-01-03-13
                yyyy-MM-dd-HH fr-FR true 2020-12-31-13|2021-01-01-13|2024-12-29-13|2024-12-30-13|2026-03-29-01|2026-03-29-03|2027-01-01-00|2027-01-03-13
                yyyy-MM-dd-HH th-TH false 2563-12-31-13|2564-01-01-13|2567-12-29-13|2567-12-30-13|2569-03-29-01|2569-03-29-03|2570-01-01-00|2570-01-03-13
                yyyy-MM-dd-HH th-TH true 2563-12-31-13|2564-01-01-13|2567-12-29-13|2567-12-30-13|2569-03-29-01|2569-03-29-03|2570-01-01-00|2570-01-03-13
                yyyy-MM-dd-a en-US false 2020-12-31-PM|2021-01-01-PM|2024-12-29-PM|2024-12-30-PM|2026-03-29-AM|2026-03-29-AM|2027-01-01-AM|2027-01-03-PM
                yyyy-MM-dd-a en-US true 2020-12-31-PM|2021-01-01-PM|2024-12-29-PM|2024-12-30-PM|2026-03-29-AM|2026-03-29-AM|2027-01-01-AM|2027-01-03-PM
                yyyy-MM-dd-a fr-FR false 2020-12-31-PM|2021-01-01-PM|2024-12-29-PM|2024-12-30-PM|2026-03-29-AM|2026-03-29-AM|2027-01-01-AM|2027-01-03-PM
                yyyy-MM-dd-a fr-FR true 2020-12-31-PM|2021-01-01-PM|2024-12-29-PM|2024-12-30-PM|2026-03-29-AM|2026-03-29-AM|2027-01-01-AM|2027-01-03-PM
                yyyy-MM-dd-a th-TH false 2563-12-31-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2564-01-01-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2567-12-29-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2567-12-30-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2569-03-29-\u0e01\u0e48\u0e2d\u0e19\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2569-03-29-\u0e01\u0e48\u0e2d\u0e19\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2570-01-01-\u0e01\u0e48\u0e2d\u0e19\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2570-01-03-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07
                yyyy-MM-dd-a th-TH true 2563-12-31-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2564-01-01-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2567-12-29-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2567-12-30-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2569-03-29-\u0e01\u0e48\u0e2d\u0e19\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2569-03-29-\u0e01\u0e48\u0e2d\u0e19\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2570-01-01-\u0e01\u0e48\u0e2d\u0e19\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07|2570-01-03-\u0e2b\u0e25\u0e31\u0e07\u0e40\u0e17\u0e35\u0e48\u0e22\u0e07
                yyyy-MMM-EEE en-US false 2020-Dec-Thu|2021-Jan-Fri|2024-Dec-Sun|2024-Dec-Mon|2026-Mar-Sun|2026-Mar-Sun|2027-Jan-Fri|2027-Jan-Sun
                yyyy-MMM-EEE en-US true 2020-Dec-Thu|2021-Jan-Fri|2024-Dec-Sun|2024-Dec-Mon|2026-Mar-Sun|2026-Mar-Sun|2027-Jan-Fri|2027-Jan-Sun
                yyyy-MMM-EEE fr-FR false 2020-d\u00e9c.-jeu.|2021-janv.-ven.|2024-d\u00e9c.-dim.|2024-d\u00e9c.-lun.|2026-mars-dim.|2026-mars-dim.|2027-janv.-ven.|2027-janv.-dim.
                yyyy-MMM-EEE fr-FR true 2020-d\u00e9c.-jeu.|2021-janv.-ven.|2024-d\u00e9c.-dim.|2024-d\u00e9c.-lun.|2026-mars-dim.|2026-mars-dim.|2027-janv.-ven.|2027-janv.-dim.
                yyyy-MMM-EEE th-TH false 2563-\u0e18.\u0e04.-\u0e1e\u0e24.|2564-\u0e21.\u0e04.-\u0e28.|2567-\u0e18.\u0e04.-\u0e2d\u0e32.|2567-\u0e18.\u0e04.-\u0e08.|2569-\u0e21\u0e35.\u0e04.-\u0e2d\u0e32.|2569-\u0e21\u0e35.\u0e04.-\u0e2d\u0e32.|2570-\u0e21.\u0e04.-\u0e28.|2570-\u0e21.\u0e04.-\u0e2d\u0e32.
                yyyy-MMM-EEE th-TH true 2563-\u0e18.\u0e04.-\u0e1e\u0e24.|2564-\u0e21.\u0e04.-\u0e28.|2567-\u0e18.\u0e04.-\u0e2d\u0e32.|2567-\u0e18.\u0e04.-\u0e08.|2569-\u0e21\u0e35.\u0e04.-\u0e2d\u0e32.|2569-\u0e21\u0e35.\u0e04.-\u0e2d\u0e32.|2570-\u0e21.\u0e04.-\u0e28.|2570-\u0e21.\u0e04.-\u0e2d\u0e32.
                yyyy-u en-US false 2020-4|2021-5|2024-7|2024-1|2026-7|2026-7|2027-5|2027-7
                yyyy-u en-US true 2020-4|2021-5|2024-7|2024-1|2026-7|2026-7|2027-5|2027-7
                yyyy-u fr-FR false 2020-4|2021-5|2024-7|2024-1|2026-7|2026-7|2027-5|2027-7
                yyyy-u fr-FR true 2020-4|2021-5|2024-7|2024-1|2026-7|2026-7|2027-5|2027-7
                yyyy-u th-TH false 2563-4|2564-5|2567-7|2567-1|2569-7|2569-7|2570-5|2570-7
                yyyy-u th-TH true 2563-4|2564-5|2567-7|2567-1|2569-7|2569-7|2570-5|2570-7
                LLLL-yy-k en-US false December-20-13|January-21-13|December-24-13|December-24-13|March-26-1|March-26-3|January-27-24|January-27-13
                LLLL-yy-k en-US true December-20-13|January-21-13|December-24-13|December-24-13|March-26-1|March-26-3|January-27-24|January-27-13
                LLLL-yy-k fr-FR false d\u00e9cembre-20-13|janvier-21-13|d\u00e9cembre-24-13|d\u00e9cembre-24-13|mars-26-1|mars-26-3|janvier-27-24|janvier-27-13
                LLLL-yy-k fr-FR true d\u00e9cembre-20-13|janvier-21-13|d\u00e9cembre-24-13|d\u00e9cembre-24-13|mars-26-1|mars-26-3|janvier-27-24|janvier-27-13
                LLLL-yy-k th-TH false \u0e18\u0e31\u0e19\u0e27\u0e32\u0e04\u0e21-63-13|\u0e21\u0e01\u0e23\u0e32\u0e04\u0e21-64-13|\u0e18\u0e31\u0e19\u0e27\u0e32\u0e04\u0e21-67-13|\u0e18\u0e31\u0e19\u0e27\u0e32\u0e04\u0e21-67-13|\u0e21\u0e35\u0e19\u0e32\u0e04\u0e21-69-1|\u0e21\u0e35\u0e19\u0e32\u0e04\u0e21-69-3|\u0e21\u0e01\u0e23\u0e32\u0e04\u0e21-70-24|\u0e21\u0e01\u0e23\u0e32\u0e04\u0e21-70-13
                LLLL-yy-k th-TH true \u0e18\u0e31\u0e19\u0e27\u0e32\u0e04\u0e21-63-13|\u0e21\u0e01\u0e23\u0e32\u0e04\u0e21-64-13|\u0e18\u0e31\u0e19\u0e27\u0e32\u0e04\u0e21-67-13|\u0e18\u0e31\u0e19\u0e27\u0e32\u0e04\u0e21-67-13|\u0e21\u0e35\u0e19\u0e32\u0e04\u0e21-69-1|\u0e21\u0e35\u0e19\u0e32\u0e04\u0e21-69-3|\u0e21\u0e01\u0e23\u0e32\u0e04\u0e21-70-24|\u0e21\u0e01\u0e23\u0e32\u0e04\u0e21-70-13
                yyyy-MM-W-F en-US false 2020-12-5-5|2021-01-1-1|2024-12-5-5|2024-12-5-5|2026-03-5-5|2026-03-5-5|2027-01-1-1|2027-01-2-1
                yyyy-MM-W-F en-US true 2020-12-5-5|2021-01-0-1|2024-12-4-5|2024-12-5-5|2026-03-4-5|2026-03-4-5|2027-01-0-1|2027-01-0-1
                yyyy-MM-W-F fr-FR false 2020-12-5-5|2021-01-0-1|2024-12-4-5|2024-12-5-5|2026-03-4-5|2026-03-4-5|2027-01-0-1|2027-01-0-1
                yyyy-MM-W-F fr-FR true 2020-12-5-5|2021-01-0-1|2024-12-4-5|2024-12-5-5|2026-03-4-5|2026-03-4-5|2027-01-0-1|2027-01-0-1
                yyyy-MM-W-F th-TH false 2563-12-5-5|2564-01-1-1|2567-12-5-5|2567-12-5-5|2569-03-5-5|2569-03-5-5|2570-01-1-1|2570-01-2-1
                yyyy-MM-W-F th-TH true 2563-12-5-5|2564-01-0-1|2567-12-4-5|2567-12-5-5|2569-03-4-5|2569-03-4-5|2570-01-0-1|2570-01-0-1
                yyyyMMdd-z-Z en-US false 20201231-CET-+0100|20210101-CET-+0100|20241229-CET-+0100|20241230-CET-+0100|20260329-CET-+0100|20260329-CEST-+0200|20270101-CET-+0100|20270103-CET-+0100
                yyyyMMdd-z-Z en-US true 20201231-CET-+0100|20210101-CET-+0100|20241229-CET-+0100|20241230-CET-+0100|20260329-CET-+0100|20260329-CEST-+0200|20270101-CET-+0100|20270103-CET-+0100
                yyyyMMdd-z-Z fr-FR false 20201231-CET-+0100|20210101-CET-+0100|20241229-CET-+0100|20241230-CET-+0100|20260329-CET-+0100|20260329-CEST-+0200|20270101-CET-+0100|20270103-CET-+0100
                yyyyMMdd-z-Z fr-FR true 20201231-CET-+0100|20210101-CET-+0100|20241229-CET-+0100|20241230-CET-+0100|20260329-CET-+0100|20260329-CEST-+0200|20270101-CET-+0100|20270103-CET-+0100
                yyyyMMdd-z-Z th-TH false 25631231-CET-+0100|25640101-CET-+0100|25671229-CET-+0100|25671230-CET-+0100|25690329-CET-+0100|25690329-CEST-+0200|25700101-CET-+0100|25700103-CET-+0100
                yyyyMMdd-z-Z th-TH true 25631231-CET-+0100|25640101-CET-+0100|25671229-CET-+0100|25671230-CET-+0100|25690329-CET-+0100|25690329-CEST-+0200|25700101-CET-+0100|25700103-CET-+0100""", String.join("\n", out));
    }

    @Test
    public void rollOverPeriods() {
        List<String> out = new ArrayList<>();
        for (String pattern : new String[]{"yyyy-MM-dd-HH-mm", "yyyy-MM-dd-HH", "yyyy-MM-dd-kk", "yyyy-MM-dd-a",
                "yyyy-MM-dd", "yyyy-DDD", "MMdd", "yyyy-u", "YYYY-ww", "yyyy-ww", "yyyy-W", "yyyy-MM", "yyyy-LLL",
                "yy", "yyyy", "YYYY"}) {
            out.add(pattern + " " + period(pattern, "en-US", false) + period(pattern, "en-US", true)
                    + period(pattern, "de-DE", false));
        }
        assertEquals("""
                yyyy-MM-dd-HH-mm 000
                yyyy-MM-dd-HH 111
                yyyy-MM-dd-kk 111
                yyyy-MM-dd-a 222
                yyyy-MM-dd 333
                yyyy-DDD 333
                MMdd 333
                yyyy-u 333
                YYYY-ww 444
                yyyy-ww 444
                yyyy-W 444
                yyyy-MM 555
                yyyy-LLL 555
                yy 666
                yyyy 666
                YYYY 6-1-1""", String.join("\n", out));
    }

    @Test
    public void badPatternIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> DatedSection.createDateFormat("yyyy-bb", Locale.US, false));
    }
}
