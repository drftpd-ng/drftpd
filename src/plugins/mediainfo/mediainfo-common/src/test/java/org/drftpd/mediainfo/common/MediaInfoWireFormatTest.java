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

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Slaves and masters of different versions exchange these classes, so their serialized form must not change. */
public class MediaInfoWireFormatTest {

    /** AsyncResponseMediaInfo written by a 5.0 slave from before serialVersionUID was declared (cb04d0b5d). */
    private static final String OLD = "rO0ABXNyADJvcmcuZHJmdHBkLm1lZGlhaW5mby5jb21tb24uQXN5bmNSZXNwb25zZU1lZGlhSW5mb9djin5lLpzTAgABTAAKX21l"
            + "ZGlhSW5mb3QAJ0xvcmcvZHJmdHBkL21lZGlhaW5mby9jb21tb24vTWVkaWFJbmZvO3hyACdvcmcuZHJmdHBkLmNvbW1vbi5uZXR3"
            + "b3JrLkFzeW5jUmVzcG9uc2WgBoBeJLeTiAIAAUwABl9pbmRleHQAEkxqYXZhL2xhbmcvU3RyaW5nO3hwdAACMDFzcgAlb3JnLmRy"
            + "ZnRwZC5tZWRpYWluZm8uY29tbW9uLk1lZGlhSW5mb4Nfnd2xvMN0AgALSgAMX2FjdEZpbGVTaXplSgAMX2NhbEZpbGVTaXplSgAJ"
            + "X2NoZWNrc3VtWgAJX3NhbXBsZU9rTAALX2F1ZGlvSW5mb3N0ABVMamF2YS91dGlsL0FycmF5TGlzdDtMAAlfZmlsZU5hbWVxAH4A"
            + "A0wADF9nZW5lcmFsSW5mb3QAE0xqYXZhL3V0aWwvSGFzaE1hcDtMAAtfcmVhbEZvcm1hdHEAfgADTAAJX3N1YkluZm9zcQB+AAdM"
            + "AA9fdXBsb2FkZWRGb3JtYXRxAH4AA0wAC192aWRlb0luZm9zcQB+AAd4cAAAAAAAAATSAAAAAAAAAAAAAAAAAADK/gFzcgATamF2"
            + "YS51dGlsLkFycmF5TGlzdHiB0h2Zx2GdAwABSQAEc2l6ZXhwAAAAAXcEAAAAAXNyABFqYXZhLnV0aWwuSGFzaE1hcAUH2sHDFmDR"
            + "AwACRgAKbG9hZEZhY3RvckkACXRocmVzaG9sZHhwP0AAAAAAAAx3CAAAABAAAAACdAAGRm9ybWF0dAADQUFDdAAITGFuZ3VhZ2V0"
            + "AAZHZXJtYW54eHQABWEubWt2cHQAAHNxAH4ACgAAAAB3BAAAAAB4cQB+ABNzcQB+AAoAAAAAdwQAAAAAeA==";

    @Test
    public void theReplyOfAnOlderSlaveIsRead() throws Exception {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(OLD)))) {
            AsyncResponseMediaInfo reply = (AsyncResponseMediaInfo) in.readObject();
            assertEquals("01", reply.getIndex());
            assertEquals("a.mkv", reply.getMediaInfo().getFileName());
            assertEquals(0xCAFEL, reply.getMediaInfo().getChecksum());
            assertEquals("German", reply.getMediaInfo().getAudioInfos().getFirst().get("Language"));
        }
    }

    /** What an older master checks before it reads the reply. */
    @Test
    public void theVersionsAreThoseOlderMastersKnow() {
        assertEquals(-8980285556458208396L, ObjectStreamClass.lookup(MediaInfo.class).getSerialVersionUID());
        assertEquals(-2926343057392624429L, ObjectStreamClass.lookup(AsyncResponseMediaInfo.class).getSerialVersionUID());
    }
}
