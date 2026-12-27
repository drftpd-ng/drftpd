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
package org.drftpd.jobs.master;

import org.drftpd.master.cron.SafeTimerTask;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.slave.exceptions.ObjectNotFoundException;

import java.io.FileNotFoundException;
import java.util.*;

/**
 * @author zubov
 * @version $Id$
 */
public class JobManager implements PluginInterface {
    private static final Logger logger = LogManager.getLogger(JobManager.class);

    private boolean _isStopped = false;

    private Set<Job> _queuedJobSet;

    private boolean _useCRC;

    private boolean _useSSL;

    private long _sleepSeconds;

    private TimerTask _runJob = null;

    /**
     * Keeps track of all jobs and controls them
     */
    public JobManager() {

    }

    public synchronized void addJobsToQueue(Collection<Job> jobs) {
        ArrayList<Job> jobs2 = new ArrayList<>(jobs);
        for (Iterator<Job> jobiter = jobs2.iterator(); jobiter.hasNext(); ) {
            Job job = jobiter.next();
            Collection<RemoteSlave> slaves;
            try {
                slaves = job.getFile().getSlaves();
            } catch (FileNotFoundException e) {
                job.abort();
                jobiter.remove();
                continue;
            }

            ArrayList<RemoteSlave> destSlavesWithFile = new ArrayList<>();
            for (RemoteSlave slave : slaves) {
                if (job.getDestinationSlaves().contains(slave.getName())) {
                    destSlavesWithFile.add(slave);
                }
            }
            if (!destSlavesWithFile.isEmpty()) {
                try {
                    job.sentToSlaves(destSlavesWithFile);
                } catch (FileNotFoundException e) {
                    // I'd like to simply remove it, but I'm not sure how to handle that
                    // the job may be isDone() and the code below will throw an error if true
                    // this is going to be a small race condition since above we check if file exists
                    // bug I'm willing to accept --zubov
                }
            }
            if (job.isDone()) {
                jobiter.remove();
            }
        }
        _queuedJobSet.addAll(jobs2);
    }

    public synchronized void addJobToQueue(Job job) {
        addJobsToQueue(Collections.singletonList(job));
    }

    /**
     * Gets all jobs.
     */
    public synchronized Set<Job> getAllJobsFromQueue() {
        return Collections.unmodifiableSet(_queuedJobSet);
    }

    public synchronized Job getNextJob(Set<RemoteSlave> busySlaves, Set<Job> skipJobs) {
        for (Iterator<Job> iter = _queuedJobSet.iterator(); iter.hasNext(); ) {
            Job tempJob = iter.next();

            if (tempJob.isDone()) {
                iter.remove();

                continue;
            }

            if (tempJob.isTransferring()) {
                continue;
            }

            if (skipJobs.contains(tempJob)) {
                continue;
            }

            Collection<RemoteSlave> availableSlaves = null;

            try {
                availableSlaves = tempJob.getFile().getAvailableSlaves();
            } catch (NoAvailableSlaveException e) {
                continue; // can't transfer what isn't online
            } catch (FileNotFoundException e) {
                tempJob.abort();
                iter.remove();
                continue;
            }

            if (!canBeSent(tempJob)) {
                continue; // waits for a slave, the jobs after it don't have to
            }

            if (!busySlaves.containsAll(availableSlaves)) {
                return tempJob;
            }
        }

        return null;
    }

    /**
     * @return false if the job has to wait, because all the slaves that still need the file are offline or remerging
     */
    private static boolean canBeSent(Job job) {
        if (job.checkIfArchived()) {
            // only the cleanup is left
            return true;
        }
        try {
            for (RemoteSlave slave : withoutRemergingSlaves(job.getSlaveObjects(job.getSlavesToTransferTo()))) {
                if (slave.isAvailable()) {
                    return true;
                }
            }
            return false;
        } catch (FileNotFoundException | ObjectNotFoundException e) {
            // processJob() ends the job
            return true;
        }
    }

    public boolean isStopped() {
        return _isStopped;
    }

    public void processJob() {
        Job job = null;
        RemoteSlave sourceSlave = null;
        RemoteSlave destSlave = null;

        Collection<RemoteSlave> availableSlaves;
        try {
            availableSlaves = getGlobalContext().getSlaveManager().getAvailableSlaves();
        } catch (NoAvailableSlaveException e1) {
            return; // can't transfer with no slaves
        }

        Set<RemoteSlave> busySlavesDown = new HashSet<>();
        Set<Job> skipJobs = new HashSet<>();

        synchronized (this) {
            /*
             * this loops through and makes sure that the file is on every available
             * slave.  However this isn't the case for all archive types, so we
             * will do a check later on to see if the job is fully archived
             * with the .conf specificiations.
             */
            while (!busySlavesDown.containsAll(availableSlaves)) {
                job = getNextJob(busySlavesDown, skipJobs);
                if (job == null) {
                    return;
                }
                Collection<RemoteSlave> destinationSlaveObjects = null;
                try {
                    destinationSlaveObjects = job.getSlaveObjects(job.getDestinationSlaves());
                } catch (ObjectNotFoundException e2) {
                    logger.debug("Slave no longer exists!", e2);
                    job.abort();
                    continue;
                }

                /*
                 * Lets check and see if the file is already archived with the right number of slaves
                 * And if it is, lets not re-archive the thing if not needed.
                 *
                 * Cleanup is used to remove other files from old - not needed slaves
                 * Removejob is to remove it from this queue, and return the process
                 */
                if (job.checkIfArchived()) {
                    job.cleanup();
                    removeJobFromQueue(job);
                    return;
                }

                try {
                    sourceSlave = getGlobalContext().getSlaveSelectionManager().getASlaveForJobDownload(job.getFile(), job.getSlaveObjects(job.getSlavesToTransferTo()));
                } catch (NoAvailableSlaveException e) {
                    try {
                        busySlavesDown.addAll(job.getFile().getSlaves());
                    } catch (FileNotFoundException e1) {
                        // can't transfer
                        return;
                    }
                    continue;
                } catch (FileNotFoundException | ObjectNotFoundException e) {
                    job.abort();
                    // can't transfer
                    return;
                }

                if (sourceSlave == null) {
                    logger.debug("Unable to find a suitable job for transfer");
                    return;
                }
                try {
                    availableSlaves.removeAll(job.getFile().getSlaves());
                    destSlave = getGlobalContext().getSlaveSelectionManager().getASlaveForJobUpload(job.getFile(), withoutRemergingSlaves(destinationSlaveObjects), sourceSlave);

                    break; // we have a source slave and a destination
                    // slave,

                    // transfer!
                } catch (NoAvailableSlaveException e) {
                    // job was ready to be sent, but it had no slave that was
                    // ready to accept it
                    skipJobs.add(job);

                } catch (FileNotFoundException e) {
                    // can't transfer
                    return;
                }
            }
            // sourceSlave will always be null if destSlave is null
            if (destSlave == null /* || sourceSlave == null */) {
                // all slaves are offline or busy
                return;
            }
        }

        // file is not deleted and is available, we are ready to process

        try {
            job.transfer(useCRC(), useSecureTransfers(), sourceSlave, destSlave);
        } catch (FileNotFoundException e) {
            job.abort();
            // file is deleted, hah! stupid race conditions
            return;
        }
        if (job.isDone()) {
            logger.debug("Job is finished, removing job {}", job.getFile());
            removeJobFromQueue(job);
        }
    }

    /**
     * @return the given slaves without those that are remerging. The remerge of a slave can still process a directory
     * listing taken during a copy to it, which has the partial file: that is handled as a collision (the slave's copy
     * is deleted or renamed). A job waits for the end of the remerge to send a file to that slave.
     */
    static List<RemoteSlave> withoutRemergingSlaves(Collection<RemoteSlave> slaves) {
        List<RemoteSlave> notRemerging = new ArrayList<>(slaves);
        notRemerging.removeIf(RemoteSlave::isRemerging);
        return notRemerging;
    }

    private GlobalContext getGlobalContext() {
        return GlobalContext.getGlobalContext();
    }

    private void reload() {
        Properties p = ConfigLoader.loadPluginConfig("jobs.conf");
        _useCRC = p.getProperty("useCRC", "true").equals("true");
        _useSSL = p.getProperty("useSSLTransfers", "true").equals("true");
        _sleepSeconds = 1000 * Long.parseLong(PropertyHelper.getProperty(p,
                "sleepSeconds", "30"));
        if (_runJob != null) {
            _runJob.cancel();
            getGlobalContext().getTimer().purge();
        }
        if (_sleepSeconds <= 0) {
            _sleepSeconds = 500;
        }
        _runJob = new SafeTimerTask() {
            protected void safeRun() {
                if (_isStopped) {
                    return;
                }
                new JobTransferThread(getJobManager()).start();
            }
        };
        try {
            getGlobalContext().getTimer().schedule(_runJob, 0, _sleepSeconds);
        } catch (IllegalStateException e) {
            // Timer Already Canceled
        }
    }

    public synchronized void removeJobFromQueue(Job job) {
        // A TreeSet inserts/removes according to the results of Comparable, not .equals()/.hashCode()!
        for (Iterator<Job> iter = _queuedJobSet.iterator(); iter.hasNext(); ) {
            Job tempJob = iter.next();
            if (tempJob.equals(job)) {
                iter.remove();
                return;
            }
        }
    }

    public void startJobs() {
        _isStopped = false;
    }

    private JobManager getJobManager() {
        return this;
    }

    public void stopJob(Job job) {
        job.abort();
        removeJobFromQueue(job);
    }

    public void stopJobs() {
        _isStopped = true;
    }

    private boolean useCRC() {
        return _useCRC;
    }

    private boolean useSecureTransfers() {
        return _useSSL;
    }

    public void startPlugin() {
        // Subscribe to events
        AnnotationProcessor.process(this);
        logger.info("JobManager plugin loaded successfully");
        _queuedJobSet = new TreeSet<>(new JobComparator());
        reload();
    }

    public void stopPlugin(String reason) {
        if (_runJob != null) {
            _runJob.cancel();
            getGlobalContext().getTimer().purge();
        }
        if (_queuedJobSet != null) {
            synchronized (this) {
                for (Job job : _queuedJobSet) {
                    job.abort();
                }
                _queuedJobSet.clear();
            }
        }
        AnnotationProcessor.unprocess(this);
        logger.info("JobManager plugin unloaded successfully");
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        reload();
    }
}
