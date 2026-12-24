package org.drftpd.traffic.master;

import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The look which is taken at a stalled transfer right before it is aborted. */
class StallActionTest {

    private static class State extends TransferState {
        private boolean transfering = true;
        private TransferIndex index = new TransferIndex();
        private long bytes = 100;
        private boolean finished;
        private int aborted;

        @Override
        public boolean isTransfering() {
            return transfering;
        }

        @Override
        public RemoteSlave getTransferSlave() {
            return null;
        }

        @Override
        public synchronized TransferIndex getTransferIndex() {
            return index;
        }

        @Override
        public synchronized TransferStatus getLastStatus() {
            return new TransferStatus(1000, bytes, 0, finished, index);
        }

        @Override
        public synchronized boolean abort(String reason) {
            aborted++;
            return true;
        }
    }

    @Test
    void theSameStalledTransferIsAborted() {
        State state = new State();
        assertTrue(TrafficManager.abortIfStillStalled(state, state.index, null, 100));
        assertEquals(1, state.aborted);
    }

    @Test
    void anythingWhichChangedMeanwhileIsLeftAlone() {
        State state = new State();
        TransferIndex seen = state.index;
        assertFalse(TrafficManager.abortIfStillStalled(state, seen, null, 99), "it has moved");
        state.finished = true;
        assertFalse(TrafficManager.abortIfStillStalled(state, seen, null, 100), "it has ended");
        state.finished = false;
        state.index = new TransferIndex();
        assertFalse(TrafficManager.abortIfStillStalled(state, seen, null, 100), "the next transfer");
        state.transfering = false;
        assertFalse(TrafficManager.abortIfStillStalled(state, state.index, null, 100), "nothing runs");
        assertEquals(0, state.aborted);
    }
}
