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
package org.drftpd.master.commands.doctor;

import org.drftpd.master.indexation.LuceneEngine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks the search index: whether it is complete, and whether an unreadable one was set aside at startup.
 */
final class IndexCheck {

    static final String NAME = "index";

    private IndexCheck() {
    }

    /**
     * @param status   {@link org.drftpd.master.indexation.IndexEngineInterface#getStatus()}
     * @param indexDir the directory of the index; an unreadable index is set aside next to it
     */
    static List<CheckResult> run(Map<String, String> status, Path indexDir) {
        List<CheckResult> results = new ArrayList<>();
        String rebuild = status.get("rebuild");
        if (rebuild != null) {
            results.add(CheckResult.warn(NAME, "searches may miss files, rebuild " + rebuild));
        } else {
            results.add(CheckResult.ok(NAME, status.getOrDefault("inodes", "unknown number of") + " entries"));
        }

        Path parent = indexDir.toAbsolutePath().getParent();
        if (parent != null && Files.isDirectory(parent)) {
            try (DirectoryStream<Path> aside = Files.newDirectoryStream(parent,
                    indexDir.getFileName() + LuceneEngine.INCOMPATIBLE_SUFFIX + "*")) {
                for (Path old : aside) {
                    results.add(CheckResult.warn(NAME, "an unreadable index was set aside in " + old.getFileName()
                            + (rebuild == null ? ", delete it when you no longer need it"
                            : ", keep it until the rebuild is done")));
                }
            } catch (IOException e) {
                results.add(CheckResult.fail(NAME, parent + " can't be read: " + e.getMessage()));
            }
        }
        return results;
    }
}
