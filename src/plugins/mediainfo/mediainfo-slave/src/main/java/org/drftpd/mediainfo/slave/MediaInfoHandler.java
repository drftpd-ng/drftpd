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
package org.drftpd.mediainfo.slave;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfo;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfoStatus;
import org.drftpd.mediainfo.common.BoundedCommand;
import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.slave.Slave;
import org.drftpd.slave.protocol.AbstractHandler;
import org.drftpd.slave.protocol.SlaveProtocolCentral;

import java.io.IOException;
import java.time.Duration;
import java.util.Properties;

/**
 * Handler for MediaInfo requests.
 *
 * @author scitz0
 */
public class MediaInfoHandler extends AbstractHandler {

    private static final Logger logger = LogManager.getLogger(MediaInfo.class);

    static final String REQUIRED = "mediainfo.required";

    private final MediaInfoBinary _binary;

    private final Duration _fileTimeout;

    public MediaInfoHandler(SlaveProtocolCentral central) {
        super(central);
        Properties cfg = getSlaveObject().getConfig();
        _binary = new MediaInfoBinary(cfg.getProperty(MediaInfoBinary.SETTING));
        // The master waits as long as its own timeout of the slave, which should be the same as slave.timeout, and
        // then sets the slave offline: stop a MediaInfo that hangs before that
        long slaveTimeout = Long.parseLong(cfg.getProperty("slave.timeout", "60000").trim());
        _fileTimeout = Duration.ofMillis(Math.max(5000L, slaveTimeout * 3 / 4));
        // Logs a warning when MediaInfo is missing. The handler is loaded anyway: without it the master would
        // refuse the slave, because of a program that is only needed for the media info
        MediaInfoBinary.Status binary = _binary.status();
        if (!binary.works() && Boolean.parseBoolean(cfg.getProperty(REQUIRED, "false").trim())) {
            // the admin wants just that: no slave without media info
            throw new IllegalStateException(REQUIRED + "=true in slave.conf, but MediaInfo does not work: "
                    + binary.problem());
        }
        logger.info("Handler initialized");
    }

    @Override
    public String getProtocolName() {
        return "MediaInfoProtocol";
    }

    public AsyncResponse handleMediaInfo(AsyncCommandArgument ac) {
        MediaInfoBinary.Status binary = _binary.status();
        try {
            if (binary.works()) {
                return new AsyncResponseMediaInfo(ac.getIndex(), getMediaInfo(getSlaveObject(), ac.getArgs(), binary));
            }
            // Always return a AsyncResponseMediaInfo, master side casts it and handles null correctly
            return new AsyncResponseMediaInfo(ac.getIndex(), null);
        } catch (BoundedCommand.StartException e) {
            _binary.failed(binary, "can't be started: " + e.getMessage());
            return new AsyncResponseMediaInfo(ac.getIndex(), null);
        } catch (BoundedCommand.TimeoutException e) {
            logger.warn("MediaInfo was stopped, {} for {}", e.getMessage(), ac.getArgs());
            return new AsyncResponseMediaInfo(ac.getIndex(), null);
        } catch (IOException e) {
            return new AsyncResponseException(ac.getIndex(), e);
        }
    }

    public AsyncResponse handleMediaInfoStatus(AsyncCommandArgument ac) {
        MediaInfoBinary.Status binary = _binary.status();
        return new AsyncResponseMediaInfoStatus(ac.getIndex(), binary.version(), binary.problem());
    }

    private MediaInfo getMediaInfo(Slave slave, String path, MediaInfoBinary.Status binary) throws IOException {
        return MediaInfo.getMediaInfoFromFile(slave.getRoots().getFile(path), binary.path(), _fileTimeout);
    }
}
