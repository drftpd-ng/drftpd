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
package org.drftpd.master;

import org.drftpd.common.extensibility.PluginDependencies;
import org.drftpd.common.extensibility.PluginInterface;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class PluginStartTest {

    public static class Base implements PluginInterface {
        @Override
        public void startPlugin() {
        }

        @Override
        public void stopPlugin(String reason) {
        }
    }

    public static class First extends Base {
    }

    @PluginDependencies(refs = {First.class})
    public static class Second extends Base {
    }

    @PluginDependencies(refs = {Second.class})
    public static class Third extends Base {
    }

    @SafeVarargs
    private static List<Class<?>> start(Class<? extends PluginInterface>... plugins) {
        List<PluginInterface> started = new ArrayList<>();
        Set<Class<? extends PluginInterface>> set = new LinkedHashSet<>(List.of(plugins));
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> GlobalContext.startPlugins(set, started));
        List<Class<?>> classes = new ArrayList<>();
        started.forEach(p -> classes.add(p.getClass()));
        return classes;
    }

    @Test
    void startsAPluginAfterTheOnesItDependsOn() {
        assertEquals(List.of(First.class, Second.class, Third.class), start(Third.class, Second.class, First.class));
        assertEquals(List.of(), start());
    }

    @Test
    void aMissingDependencyLeavesOutThePluginsThatNeedItOnly() {
        assertEquals(List.of(Base.class), start(Third.class, Second.class, Base.class));
    }
}
