package org.drftpd.jobs.master;

import org.drftpd.master.slavemanagement.RemoteSlave;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A job must not copy a file to a slave that is remerging: the remerge can process a listing taken during the copy.
 */
public class JobManagerTest {

    @Test
    public void remergingSlavesAreNotDestinations() {
        RemoteSlave remerging = new RemoteSlave("jobRemerging");
        RemoteSlave online = new RemoteSlave("jobOnline");
        remerging.setRemerging(true);

        assertEquals(List.of(online), JobManager.withoutRemergingSlaves(List.of(remerging, online)));
    }

    /** Characterization: without a remerge every destination slave is kept, as before. */
    @Test
    public void slavesNotRemergingAreKept() {
        RemoteSlave first = new RemoteSlave("jobFirst");
        RemoteSlave second = new RemoteSlave("jobSecond");
        second.setRemerging(true);
        second.setRemerging(false);

        assertEquals(List.of(first, second), JobManager.withoutRemergingSlaves(List.of(first, second)));
    }
}
