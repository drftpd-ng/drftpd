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
package org.drftpd.master.tests;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Properties;

/**
 * Gives the GlobalContext an empty master.conf during each test, so code that reads a setting gets its default
 * instead of logging that there is no config. Use it with ExtendWith.
 */
public class EmptyMainConfig implements BeforeEachCallback, AfterEachCallback {

    private GlobalContext _context;
    private Object _previous;

    private static Field config() throws NoSuchFieldException {
        Field f = GlobalContext.class.getDeclaredField("_config");
        f.setAccessible(true);
        return f;
    }

    @Override
    public void beforeEach(ExtensionContext extensionContext) throws Exception {
        Properties main = new Properties();
        _context = GlobalContext.getGlobalContext();
        _previous = config().get(_context);
        config().set(_context, Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConfigInterface.class},
                (proxy, method, args) -> method.getName().equals("getMainProperties") ? main : null));
    }

    @Override
    public void afterEach(ExtensionContext extensionContext) throws Exception {
        config().set(_context, _previous);
    }
}
