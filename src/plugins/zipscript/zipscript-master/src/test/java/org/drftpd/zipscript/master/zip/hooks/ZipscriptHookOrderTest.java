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
package org.drftpd.zipscript.master.zip.hooks;

import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.zipscript.master.sfv.hooks.ZipscriptPostHook;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The zip integrity check deletes a bad zip, so it has to run before the hook that publishes the
 * transfer event (and with it the NEW and COMPLETE announces) for the file.
 */
class ZipscriptHookOrderTest {

    private static int priority(Class<?> type, String method) throws NoSuchMethodException {
        Method m = type.getMethod(method, CommandRequest.class, CommandResponse.class);
        return m.getAnnotation(CommandHook.class).priority();
    }

    @Test
    void zipIntegrityCheckRunsBeforeSfvPostCheck() throws NoSuchMethodException {
        int integrity = priority(ZipscriptZipPostHook.class, "doZipscriptSTORZipPostCheck");
        int sfv = priority(ZipscriptPostHook.class, "doZipscriptSTORPostCheck");
        assertTrue(integrity < sfv, "integrity " + integrity + " must be below sfv " + sfv);
    }

    @Test
    void zipEventIsPublishedAfterSfvPostCheck() throws NoSuchMethodException {
        // the SFV hook deletes a zip whose checksum does not match the SFV, no event may be published before
        int event = priority(ZipscriptZipPostHook.class, "doZipscriptSTORZipEventHook");
        int sfv = priority(ZipscriptPostHook.class, "doZipscriptSTORPostCheck");
        assertTrue(event > sfv, "event " + event + " must be above sfv " + sfv);
    }
}
