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
package org.drftpd.master.io;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * @author mog
 * @version $Id$
 */
public class SafeFileOutputStream extends OutputStream {
    private static final String TEMP_PREFIX = ".tmp-";

    private static final String TEMP_SUFFIX = ".tmp";

    private final File _actualFile;

    private FileOutputStream _out;

    private final File _tempFile;

    // failed until it works
    private boolean failed = true;

    public SafeFileOutputStream(File file) throws IOException {
        _actualFile = file;

        if (!_actualFile.getAbsoluteFile().getParentFile().canWrite()) {
            throw new IOException("Can't write to target dir");
        }

        File dir = _actualFile.getParentFile();

        if (dir == null) {
            dir = new File(".");
        }
        // The temp name is short and does not depend on the target name: a target named with the maximum
        // file name length (255) would otherwise get a temp name over the limit.
        _tempFile = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, dir);
        _out = new FileOutputStream(_tempFile);
    }

    public SafeFileOutputStream(String fileName) throws IOException {
        this(new File(fileName));
    }

    public void close() throws IOException {
        if (_out == null) {
            return;
        }
        try {
            _out.flush();
            if (!failed) {
                // make sure the data is on disk before it replaces the old file
                _out.getFD().sync();
            }
        } catch (IOException e) {
            failed = true;
            deleteTempFileAfterClose();
            throw e;
        } finally {
            closeQuietly();
        }
        if (failed) {
            // nothing usable was written: don't leave the temporary file behind
            deleteTempFile();
        } else {
            try {
                AtomicFiles.replace(_tempFile.toPath(), _actualFile.toPath());
            } catch (IOException e) {
                deleteTempFile();
                throw new IOException("Failed to replace " + _actualFile + " with " + _tempFile, e);
            }
        }
    }

    private void closeQuietly() throws IOException {
        FileOutputStream out = _out;
        if (out == null) {
            // already closed, for example by deleteTempFileAfterClose() after a failed flush or sync
            return;
        }
        _out = null;
        out.close();
    }

    private void deleteTempFileAfterClose() {
        try {
            closeQuietly();
        } catch (IOException ignored) {
            // the original failure is reported
        }
        deleteTempFile();
    }

    private void deleteTempFile() {
        if (_tempFile.exists() && !_tempFile.delete()) {
            _tempFile.deleteOnExit();
        }
    }

    public void flush() throws IOException {
        _out.flush();
    }

    public void write(int b) throws IOException {
        try {
            _out.write(b);
            // ensures the file gets written to
            failed = false;
        } catch (IOException e) {
            failed = true;
            throw e;
        }
    }
}
