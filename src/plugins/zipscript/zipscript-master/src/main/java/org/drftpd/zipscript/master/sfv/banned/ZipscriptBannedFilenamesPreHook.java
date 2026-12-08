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
package org.drftpd.zipscript.master.sfv.banned;

import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandRequestInterface;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.vfs.FileHandle;

import java.util.Properties;
import java.util.function.Supplier;

/**
 * Refuses STOR of files whose name matches {@code banned.filenames} in zipscript.conf (off when empty).
 */
public class ZipscriptBannedFilenamesPreHook {

    // parsed once and again on SITE RELOAD, so STOR does not read zipscript.conf every time.
    // static so the sfv pre check applies the same list as this hook; null until first use or plugin start
    private static volatile BannedFilenames _banned;

    // where the list is read from, replaced in tests
    static Supplier<Properties> _confSource = () -> ConfigLoader.loadPluginConfig("zipscript.conf");

    public ZipscriptBannedFilenamesPreHook() {
        AnnotationProcessor.process(this);
        loadConf();
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        loadConf();
    }

    /**
     * @return true if the currently loaded banned.filenames list refuses this file name in this directory
     */
    public static boolean isBanned(String dirPath, String name) {
        return current().isBanned(dirPath, name);
    }

    private static BannedFilenames current() {
        BannedFilenames banned = _banned;
        if (banned == null) {
            // the sfv pre check can run before this hook was created: never see an uninitialised list
            synchronized (ZipscriptBannedFilenamesPreHook.class) {
                banned = _banned;
                if (banned == null) {
                    banned = BannedFilenames.fromProperties(_confSource.get());
                    _banned = banned;
                }
            }
        }
        return banned;
    }

    static void setBanned(BannedFilenames banned) {
        _banned = banned;
    }

    private void loadConf() {
        _banned = BannedFilenames.fromProperties(_confSource.get());
    }

    // runs after the sfv pre check (priority 10): pre hooks all run and the last denial sets the reply,
    // so this keeps the clearer "file name is not allowed" message for banned names
    @CommandHook(commands = "doSTOR", priority = 11, type = HookType.PRE)
    public CommandRequestInterface doBannedFilenamesPreCheck(CommandRequest request) {
        if (!request.hasArgument()) {
            return request;
        }
        BannedFilenames banned = current();
        if (banned.isEmpty()) {
            return request;
        }
        FileHandle file = request.getCurrentDirectory().getNonExistentFileHandle(request.getArgument());
        if (banned.isBanned(file.getParent().getPath(), file.getName())) {
            request.setAllowed(false);
            request.setDeniedResponse(new CommandResponse(553,
                    "Requested action not taken. File name is not allowed on this site."));
        }
        return request;
    }
}
