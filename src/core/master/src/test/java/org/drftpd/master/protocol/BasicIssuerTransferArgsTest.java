package org.drftpd.master.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class BasicIssuerTransferArgsTest {

    @Test
    void theGraceIsOnlySentWhenSet() {
        assertArrayEquals(new String[]{"a", "b"}, BasicIssuer.transferArgs(0, "a", "b"));
        assertArrayEquals(new String[]{"a", "b", "2000"}, BasicIssuer.transferArgs(2000, "a", "b"));
    }
}
