package org.drftpd.archive.master;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArchivePathPrefixTest {
    @Test
    void pathPrefixRespectsSeparators() {
        assertTrue(Archive.isSameOrChildPath("/ARCHIVE/Foo", "/ARCHIVE/Foo"));
        assertTrue(Archive.isSameOrChildPath("/ARCHIVE/Foo/CD1", "/ARCHIVE/Foo"));
        assertTrue(Archive.isSameOrChildPath("/ARCHIVE/Foo", "/"));
        assertFalse(Archive.isSameOrChildPath("/ARCHIVE/Foo.Bar", "/ARCHIVE/Foo"));
        assertFalse(Archive.isSameOrChildPath("/ARCHIVE/Foo", "/ARCHIVE/Foo/CD1"));
    }
}
