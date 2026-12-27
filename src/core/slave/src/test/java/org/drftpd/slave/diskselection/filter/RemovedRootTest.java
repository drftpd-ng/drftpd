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
package org.drftpd.slave.diskselection.filter;

import org.drftpd.slave.Slave;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A root that one filter removes stays out of the choice of the filters after it. They failed on it, and the upload
 * did not get an answer.
 */
class RemovedRootTest {

    @TempDir
    Path _tmp;

    private RootCollection _roots;

    /** A Slave or filter chain without running its constructor (it needs a master connection and config files). */
    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        return (T) ((sun.misc.Unsafe) unsafeField.get(null)).allocateInstance(type);
    }

    private static void set(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    @BeforeEach
    void setUp() throws Exception {
        Slave slave = allocate(Slave.class);
        set(slave, "_rootCollectionThreads", 1);
        ArrayList<Root> roots = new ArrayList<>();
        for (String name : List.of("a", "b", "c")) {
            roots.add(new Root(Files.createDirectories(_tmp.resolve(name)).toString()));
        }
        _roots = new RootCollection(slave, roots);
    }

    private Root best(String... conf) throws Exception {
        DiskSelectionFilter chain = allocate(DiskSelectionFilter.class);
        set(chain, "_rootCollection", _roots);
        Properties p = new Properties();
        ArrayList<DiskFilter> filters = new ArrayList<>();
        for (String line : conf) {
            p.setProperty(line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        }
        for (int i = 1; p.containsKey(i + ".filter"); i++) {
            filters.add(switch (p.getProperty(i + ".filter")) {
                case "priority" -> new PriorityFilter(chain, p, i);
                case "matchdir" -> new MatchdirFilter(chain, p, i);
                case "minfreespace" -> new MinfreespaceFilter(chain, p, i);
                case "randomspread" -> new RandomspreadFilter(chain, p, i);
                case "cycle" -> new CycleFilter(chain, p, i);
                default -> throw new IllegalArgumentException(Arrays.toString(conf));
            });
        }
        set(chain, "_filters", filters);
        return chain.getBestRoot("/GAMES/Rel");
    }

    private Root root(int number) {
        return _roots.getRootList().get(number - 1);
    }

    @Test
    void randomspreadOnlyPicksARootThatIsLeft() throws Exception {
        for (int i = 0; i < 100; i++) {
            assertEquals(root(1), best("1.filter=matchdir", "1.match=/GAMES*", "1.assign=2+remove 3+remove",
                    "2.filter=randomspread"));
        }
    }

    @Test
    void randomspreadUsesEveryRootThatIsLeft() throws Exception {
        List<Root> seen = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Root root = best("1.filter=priority", "1.assign=2+remove", "2.filter=randomspread");
            if (!seen.contains(root)) {
                seen.add(root);
            }
        }
        assertEquals(2, seen.size());
        assertFalse(seen.contains(root(2)));
    }

    @Test
    void pointsForARemovedRootAreIgnored() throws Exception {
        assertEquals(root(3), best("1.filter=priority", "1.assign=2+remove",
                "2.filter=priority", "2.assign=2+1000 3+10"));
        // more than any disk has: every root gets negative points
        assertNotNull(best("1.filter=priority", "1.assign=2+remove",
                "2.filter=minfreespace", "2.minfreespace=8000PB", "2.multiplier=1", "2.assign=all"));
    }

    @Test
    void noRootIsLeft() throws Exception {
        assertNull(best("1.filter=priority", "1.assign=1+remove 2+remove 3+remove",
                "2.filter=randomspread", "3.filter=cycle"));
    }
}
