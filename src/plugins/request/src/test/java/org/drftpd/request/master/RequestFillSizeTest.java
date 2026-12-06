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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

public class RequestFillSizeTest {

    private static final long MIN = RequestSettings.DEFAULT_FILL_MIN_SIZE;

    private static Request.FillCheck check(String user, boolean override, long minSize, List<Map.Entry<String, Long>> files) {
        return Request.checkFill(user, override, files, minSize);
    }

    @Test
    public void oneByteFillIsRefused() {
        assertEquals(Request.FillCheck.TOO_SMALL, check("alice", false, MIN, List.of(Map.entry("alice", 1L))));
        // the override permission does not lift the size rule
        assertEquals(Request.FillCheck.TOO_SMALL, check("siteop", true, MIN, List.of(Map.entry("alice", 1L))));
    }

    @Test
    public void emptyFillIsRefused() {
        assertEquals(Request.FillCheck.EMPTY, check("alice", false, MIN, List.of()));
        assertEquals(Request.FillCheck.EMPTY, check("alice", false, MIN, List.of(Map.entry("alice", 0L))));
        assertEquals(Request.FillCheck.EMPTY, check("siteop", true, MIN, List.of(Map.entry("alice", 0L))));
    }

    @Test
    public void justBelowTheMinimumIsRefused() {
        assertEquals(Request.FillCheck.TOO_SMALL,
                check("alice", false, MIN, List.of(Map.entry("alice", MIN / 2), Map.entry("bob", MIN / 2 - 1))));
    }

    @Test
    public void atOrOverTheMinimumIsAccepted() {
        assertEquals(Request.FillCheck.ALLOWED, check("alice", false, MIN, List.of(Map.entry("alice", MIN))));
        assertEquals(Request.FillCheck.ALLOWED, check("alice", false, MIN, List.of(Map.entry("alice", MIN * 100))));
        // own files add up
        assertEquals(Request.FillCheck.ALLOWED,
                check("alice", false, MIN, List.of(Map.entry("alice", MIN / 2), Map.entry("alice", MIN / 2), Map.entry("bob", 5L))));
        // with the override, the files of the whole directory count
        assertEquals(Request.FillCheck.ALLOWED,
                check("siteop", true, MIN, List.of(Map.entry("alice", MIN / 2), Map.entry("bob", MIN / 2))));
    }

    @Test
    public void ownFilesMustReachTheMinimum() {
        // a 1-byte file next to somebody else's release does not let alice fill the request
        List<Map.Entry<String, Long>> files = List.of(Map.entry("alice", 1L), Map.entry("bob", 700L * 1024L * 1024L));
        assertEquals(Request.FillCheck.TOO_SMALL, check("alice", false, MIN, files));
        assertEquals(Request.FillCheck.ALLOWED, check("bob", false, MIN, files));
        assertEquals(Request.FillCheck.ALLOWED, check("siteop", true, MIN, files));
        assertEquals(Request.FillCheck.TOO_SMALL,
                check("alice", false, MIN, List.of(Map.entry("alice", MIN / 2), Map.entry("bob", MIN / 2))));
    }

    @Test
    public void ownershipIsCheckedBeforeSize() {
        assertEquals(Request.FillCheck.NOT_UPLOADER, check("carol", false, MIN, List.of(Map.entry("alice", 1L))));
        assertEquals(Request.FillCheck.NOT_UPLOADER, check("carol", false, MIN, List.of(Map.entry("carol", 0L), Map.entry("alice", 1L))));
    }

    @Test
    public void ownershipIsStillChecked() {
        assertEquals(Request.FillCheck.NOT_UPLOADER, check("alice", false, MIN, List.of(Map.entry("bob", MIN))));
        assertEquals(Request.FillCheck.ALLOWED, check("siteop", true, MIN, List.of(Map.entry("bob", MIN))));
        // an empty file of the filler next to the real content does not make him an uploader
        assertEquals(Request.FillCheck.NOT_UPLOADER,
                check("alice", false, MIN, List.of(Map.entry("alice", 0L), Map.entry("bob", MIN))));
    }

    @Test
    public void defaultIsOneMebibyte() {
        assertEquals(1024L * 1024L, RequestSettings.DEFAULT_FILL_MIN_SIZE);
        assertEquals(RequestSettings.DEFAULT_FILL_MIN_SIZE, RequestSettings.parseFillMinSize(null));
    }

    @Test
    public void validValuesAreRead() {
        assertEquals(5_000_000L, RequestSettings.parseFillMinSize("5000000"));
        assertEquals(10L * 1024L * 1024L, RequestSettings.parseFillMinSize("10MiB"));
        assertEquals(2_000_000L, RequestSettings.parseFillMinSize(" 2MB "));
        assertEquals(1L, RequestSettings.parseFillMinSize("1"));
        assertEquals(500L * 1024L, RequestSettings.parseFillMinSize("500KiB"));
        assertEquals(1_000_000_000L, RequestSettings.parseFillMinSize("1g"));
        assertEquals(1000L, RequestSettings.parseFillMinSize("1000B"));
        // the cap itself is accepted
        assertEquals(RequestSettings.FILL_MIN_SIZE_MAX, RequestSettings.parseFillMinSize("1TiB"));
        assertEquals(1024L * 1024L * 1024L * 1024L, RequestSettings.FILL_MIN_SIZE_MAX);
    }

    @Test
    public void invalidValuesWarnAndUseTheDefault() {
        for (String bad : new String[]{"", "abc", "-1", "-5MiB", "0", "10Q", "1.5.5M",
                "1e30", "Infinity", "0x10p0", "NaN", "1.5MiB", "+5", "1TiB1", "2TiB", "1025GiB", "1EiB",
                "99999999999999999999", "5 MiB", "0x10"}) {
            List<String> warnings = new CopyOnWriteArrayList<>();
            AbstractAppender appender = new AbstractAppender("RequestFillSizeTest", null, null, true, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    if (event.getLevel().isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)) {
                        warnings.add(event.getMessage().getFormattedMessage());
                    }
                }
            };
            appender.start();
            Logger logger = (Logger) LogManager.getLogger(RequestSettings.class);
            logger.addAppender(appender);
            try {
                assertEquals(RequestSettings.DEFAULT_FILL_MIN_SIZE, RequestSettings.parseFillMinSize(bad), bad);
            } finally {
                logger.removeAppender(appender);
                appender.stop();
            }
            assertEquals(1, warnings.size(), bad);
            assertTrue(warnings.get(0).contains(RequestSettings.FILL_MIN_SIZE_KEY), warnings.get(0));
        }
    }

    private static java.util.Properties conf(String minSize) {
        java.util.Properties p = new java.util.Properties();
        if (minSize != null) {
            p.setProperty(RequestSettings.FILL_MIN_SIZE_KEY, minSize);
        }
        return p;
    }

    @Test
    public void repeatedReloadsWarnOncePerInvalidValue() {
        List<String> warnings = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("RequestFillSizeReloadTest", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)) {
                    warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        appender.start();
        Logger logger = (Logger) LogManager.getLogger(RequestSettings.class);
        logger.addAppender(appender);
        try {
            // one reload event reaches reload() once per command instance
            RequestSettings settings = new RequestSettings(conf("1e30"));
            for (int i = 0; i < 9; i++) {
                settings.reload(conf("1e30"));
                assertEquals(RequestSettings.DEFAULT_FILL_MIN_SIZE, settings.getRequestFillMinSize());
            }
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains(RequestSettings.FILL_MIN_SIZE_KEY), warnings.get(0));

            // a different invalid value warns again, once
            settings.reload(conf("0x10p0"));
            settings.reload(conf("0x10p0"));
            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.get(1).contains("0x10p0"), warnings.get(1));

            // after a valid value, the same invalid value warns again
            settings.reload(conf("5MiB"));
            assertEquals(5L * 1024L * 1024L, settings.getRequestFillMinSize());
            settings.reload(conf("1e30"));
            settings.reload(conf("1e30"));
            assertEquals(3, warnings.size(), warnings.toString());

            // no line is not invalid
            settings.reload(conf(null));
            assertEquals(RequestSettings.DEFAULT_FILL_MIN_SIZE, settings.getRequestFillMinSize());
            assertEquals(3, warnings.size(), warnings.toString());
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
    }
}
