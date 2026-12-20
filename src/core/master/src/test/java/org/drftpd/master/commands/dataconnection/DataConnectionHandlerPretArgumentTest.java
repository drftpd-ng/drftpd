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
package org.drftpd.master.commands.dataconnection;

import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * After a PRET, the slave transfer uses the file PRET named while the RETR/STOR pre-hooks (download/upload
 * permissions, credits, dupe checks...) only see the RETR/STOR argument. A RETR/STOR whose command or path differs
 * from the PRET one must be refused with 503 before anything is transferred.
 */
public class DataConnectionHandlerPretArgumentTest {

    private static final DirectoryHandle ROOT = new DirectoryHandle("/");

    private DataConnectionHandler _handler;
    private BaseFtpConnection _conn;

    @BeforeEach
    public void setUp() {
        _handler = new DataConnectionHandler();
        // no socket, no user: the checks under test come before both
        _conn = new BaseFtpConnection() {
        };
        // as after PROT P, so transfer() does not look up the denydatauncrypted permission
        _conn.getTransferState().setSendFilesEncrypted(true);
    }

    private CommandRequest request(String command, String argument, DirectoryHandle cwd) {
        return new CommandRequest(command, argument, cwd, null, _conn, new Properties());
    }

    /** What a successful PRET leaves behind (see setTransferFileFromPRETRequest), from {@code cwd}. */
    private TransferState pret(String pretLine, DirectoryHandle cwd) {
        TransferState ts = _conn.getTransferState();
        FtpRequest pret = new FtpRequest(pretLine);
        ts.setPreTransferRequest(pret);
        ts.setPretPath(DataConnectionHandler.pretPath(cwd, pret.getArgument()));
        return ts;
    }

    // --- the bypass: PRET one path, transfer another ---

    @Test
    public void retrOfAnotherFileAfterPretRetrAndPasvIs503() {
        pret("RETR denied/file.bin", ROOT).setPasv(true);
        assertEquals(503, _handler.doRETR(request("RETR", "allowed/file.bin", ROOT)).getCode());
    }

    @Test
    public void retrOfAnotherFileAfterPretRetrAndPortIs503() {
        pret("RETR denied/file.bin", ROOT).setPortAddress(new InetSocketAddress("127.0.0.1", 50000));
        assertEquals(503, _handler.doRETR(request("RETR", "allowed/file.bin", ROOT)).getCode());
    }

    @Test
    public void storOfAnotherFileAfterPretStorAndPasvIs503() {
        pret("STOR a.bin", ROOT).setPasv(true);
        assertEquals(503, _handler.doSTOR(request("STOR", "b.bin", ROOT)).getCode());
    }

    @Test
    public void retrAfterPretStorAndPortIs503() {
        // the PASV case was already refused; PORT must be refused the same way
        pret("STOR file.bin", ROOT).setPortAddress(new InetSocketAddress("127.0.0.1", 50000));
        assertEquals(503, _handler.doRETR(request("RETR", "file.bin", ROOT)).getCode());
    }

    @Test
    public void mismatchResetsTheTransferState() {
        pret("RETR denied/file.bin", ROOT).setPasv(true);
        _handler.doRETR(request("RETR", "allowed/file.bin", ROOT));
        TransferState ts = _conn.getTransferState();
        assertFalse(ts.isPreTransfer());
        assertNull(ts.getPretPath());
        assertNull(ts.getTransferFile());
    }

    // --- the comparison itself ---

    private static void assertMatches(String pretLine, DirectoryHandle pretCwd, String cmd, String argument,
                                      DirectoryHandle cwd) {
        TransferState ts = new TransferState();
        FtpRequest pret = new FtpRequest(pretLine);
        ts.setPreTransferRequest(pret);
        if (pret.hasArgument()) { // PRET LIST does not set a path
            ts.setPretPath(DataConnectionHandler.pretPath(pretCwd, pret.getArgument()));
        }
        assertNull(DataConnectionHandler.checkPretMatchesTransfer(ts, cmd, cwd, argument),
                pretLine + " then " + cmd + " " + argument);
    }

    private static void assertRefused(String pretLine, DirectoryHandle pretCwd, String cmd, String argument,
                                      DirectoryHandle cwd) {
        TransferState ts = new TransferState();
        FtpRequest pret = new FtpRequest(pretLine);
        ts.setPreTransferRequest(pret);
        if (pret.hasArgument()) { // PRET LIST does not set a path
            ts.setPretPath(DataConnectionHandler.pretPath(pretCwd, pret.getArgument()));
        }
        assertEquals(503, DataConnectionHandler.checkPretMatchesTransfer(ts, cmd, cwd, argument).getCode(),
                pretLine + " then " + cmd + " " + argument);
    }

    @Test
    public void sameArgumentMatchesRelativeAndAbsolute() {
        DirectoryHandle dir = new DirectoryHandle("/incoming/Some.Release");
        assertMatches("RETR file.bin", dir, "RETR", "file.bin", dir);
        assertMatches("RETR /incoming/Some.Release/file.bin", dir, "RETR", "/incoming/Some.Release/file.bin", dir);
        assertMatches("STOR file.bin", dir, "STOR", "file.bin", dir);
        assertMatches("STOR /incoming/Some.Release/file.bin", dir, "STOR", "/incoming/Some.Release/file.bin", dir);
        assertMatches("RETR file.bin", ROOT, "RETR", "file.bin", ROOT);
        assertMatches("RETR /file.bin", ROOT, "RETR", "/file.bin", ROOT);
    }

    @Test
    public void relativeAndAbsoluteFormsOfTheSamePathMatch() {
        DirectoryHandle dir = new DirectoryHandle("/incoming/Some.Release");
        assertMatches("RETR file.bin", dir, "RETR", "/incoming/Some.Release/file.bin", dir);
        assertMatches("STOR /incoming/Some.Release/file.bin", dir, "STOR", "file.bin", dir);
        assertMatches("RETR file.bin", ROOT, "RETR", "/file.bin", ROOT);
        assertMatches("RETR sub/file.bin", ROOT, "RETR", "/sub/file.bin", ROOT);
    }

    @Test
    public void pathsWithSpacesMatch() {
        DirectoryHandle dir = new DirectoryHandle("/incoming/My Release");
        assertMatches("RETR my file.bin", dir, "RETR", "my file.bin", dir);
        assertMatches("STOR /incoming/My Release/my file.bin", dir, "STOR", "my file.bin", dir);
        assertRefused("RETR my file.bin", dir, "RETR", "my  file.bin", dir);
    }

    @Test
    public void commandIsComparedCaseInsensitively() {
        assertMatches("retr file.bin", ROOT, "retr", "file.bin", ROOT);
    }

    @Test
    public void otherPathIsRefused() {
        assertRefused("RETR denied/file.bin", ROOT, "RETR", "allowed/file.bin", ROOT);
        assertRefused("RETR /denied/file.bin", ROOT, "RETR", "/allowed/file.bin", ROOT);
        assertRefused("STOR a.bin", ROOT, "STOR", "b.bin", ROOT);
        assertRefused("RETR file.bin", ROOT, "RETR", "file.bin.extra", ROOT);
    }

    @Test
    public void sameArgumentFromAnotherDirectoryIsRefused() {
        // PRET in a directory the user may not download from, CWD elsewhere, RETR of the same name
        assertRefused("RETR file.bin", new DirectoryHandle("/denied"), "RETR", "file.bin",
                new DirectoryHandle("/allowed"));
    }

    @Test
    public void otherCommandIsRefused() {
        assertRefused("RETR file.bin", ROOT, "STOR", "file.bin", ROOT);
        assertRefused("STOR file.bin", ROOT, "RETR", "file.bin", ROOT);
        assertRefused("LIST", ROOT, "RETR", "file.bin", ROOT);
    }

    /** PRET of a command it cannot plan (e.g. a client probing PRET SIZE) is refused and keeps the PRET (RFC 0007),
     * but it plans nothing, so it must not make a later RETR/STOR (e.g. after a fallback to PORT) fail */
    @Test
    public void unsupportedPretDoesNotBlockTheTransfer() {
        CommandResponse r = _handler.doPRET(request("PRET", "SIZE file.bin", ROOT));
        assertEquals(504, r.getCode());
        assertNotNull(_conn.getTransferState().getPretRequest());
        assertNull(DataConnectionHandler.checkPretMatchesTransfer(_conn.getTransferState(), "RETR", ROOT, "other.bin"));
    }

    @Test
    public void noPretIsNotChecked() {
        assertNull(DataConnectionHandler.checkPretMatchesTransfer(new TransferState(), "RETR", ROOT, "file.bin"));
    }
}
