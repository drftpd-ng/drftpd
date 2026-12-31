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
package org.drftpd.mediainfo.common;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Runs a program without a shell and returns what it printed. It is stopped, with the programs it started, when it
 * takes too long, so a program that hangs never blocks the caller for longer than the given time.
 */
public final class BoundedCommand {

    /** Output kept in memory. The rest is read and thrown away, so that the program can go on. */
    static final int MAX_OUTPUT = 4 * 1024 * 1024;

    /** The program did not start: it is missing, not executable or built for another system. */
    @SuppressWarnings("serial")
    public static class StartException extends IOException {
        StartException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** The program was stopped because it took too long. */
    @SuppressWarnings("serial")
    public static class TimeoutException extends IOException {
        TimeoutException(Duration timeout) {
            super("no result within " + timeout.toSeconds() + " seconds");
        }
    }

    public record Result(int exitCode, String output) {
    }

    private BoundedCommand() {
    }

    /**
     * @param withErrors true to return the error output too, false to drop it
     * @param command    the program and its arguments, handed over as they are
     */
    public static Result run(Duration timeout, boolean withErrors, String... command) throws IOException {
        long end = System.nanoTime() + timeout.toNanos();
        ProcessBuilder builder = new ProcessBuilder(command);
        if (withErrors) {
            builder.redirectErrorStream(true);
        } else {
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        }
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new StartException(e);
        }
        try {
            process.getOutputStream().close();
            CompletableFuture<String> output = new CompletableFuture<>();
            Thread.ofPlatform().daemon().name("output of " + command[0]).start(() -> read(process.getInputStream(), output));
            if (!process.waitFor(end - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw new TimeoutException(timeout);
            }
            // a program started by this one can keep the output open after the end, so this has a limit as well
            return new Result(process.exitValue(),
                    output.get(Math.max(end - System.nanoTime(), TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS));
        } catch (java.util.concurrent.TimeoutException e) {
            throw new TimeoutException(timeout);
        } catch (ExecutionException e) {
            throw new IOException("unable to read the output of " + command[0], e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while " + command[0] + " was running", e);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    private static void read(InputStream in, CompletableFuture<String> output) {
        try (in) {
            ByteArrayOutputStream kept = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                kept.write(buffer, 0, Math.min(n, MAX_OUTPUT - kept.size()));
            }
            output.complete(kept.toString(Charset.defaultCharset()));
        } catch (IOException | RuntimeException e) {
            output.completeExceptionally(e);
        }
    }
}
