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
package org.drftpd.master.glftpd;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * drftpd-glftpd-check: tells what of a glftpd installation DrFTPD can take over. Reads only.
 */
public final class GlftpdCheck {

    private GlftpdCheck() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length < 1 || args.length > 2 || args[0].startsWith("-")) {
            err.println("usage: drftpd-glftpd-check <glftpd.conf> [glftpd directory]");
            err.println("The directory is the rootpath of glftpd, with etc/ and ftp-data/ in it. Default: the");
            err.println("directory of glftpd.conf if it holds them, otherwise the rootpath named in glftpd.conf.");
            return 2;
        }
        Path conf = Path.of(args[0]);
        if (!Files.isRegularFile(conf)) {
            err.println("No such file: " + conf);
            return 1;
        }
        try {
            Path root = args.length == 2 ? Path.of(args[1]) : GlftpdSite.defaultRoot(conf);
            GlftpdPlan plan = GlftpdConverter.convert(GlftpdSite.load(conf, root));
            plan.getItems().forEach(item -> out.println(item.toLine()));
            out.println();
            plan.getPermissions().forEach(out::println);
            out.println();
            out.println(plan.summary());
            return 0;
        } catch (Exception e) {
            // the message of an exception could quote a line with a password hash
            err.println("Unable to check " + conf + ": " + e.getClass().getSimpleName());
            return 1;
        }
    }
}
