package org.drftpd.slave.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BasicHandlerGraceArgumentTest {

    @Test
    void theEighthArgumentIsOptional() {
        assertEquals(0, BasicHandler.graceArgument(new String[]{"I", "0", "1", "*@*", "/f", "0", "0"}));
        assertEquals(5000, BasicHandler.graceArgument(new String[]{"I", "0", "1", "*@*", "/f", "0", "0", "5000"}));
    }
}
