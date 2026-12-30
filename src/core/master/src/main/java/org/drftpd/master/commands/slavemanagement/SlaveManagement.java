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
package org.drftpd.master.commands.slavemanagement;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.exceptions.DuplicateElementException;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.util.Bytes;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.*;
import org.drftpd.master.event.SlaveEvent;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.network.Session;
import org.drftpd.master.slavemanagement.PassiveAddresses;
import org.drftpd.master.slavemanagement.PasvAddrWarning;
import org.drftpd.master.slavemanagement.RemergeMessage;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveDataAddresses;
import org.drftpd.master.slavemanagement.SlaveCertificatePin;
import org.drftpd.master.slavemanagement.SlaveManager;
import org.drftpd.master.slavemanagement.SlaveStatus;
import org.drftpd.master.slaveselection.filter.Filter;
import org.drftpd.master.slaveselection.filter.ScoreChart;
import org.drftpd.master.slaveselection.filter.SlaveSelectionManager;
import org.drftpd.master.vfs.CommitManager;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.VirtualFileSystem;
import org.drftpd.slave.exceptions.ObjectNotFoundException;
import org.drftpd.slave.network.Transfer;

import java.io.IOException;
import java.net.InetAddress;
import java.util.*;
import java.util.regex.PatternSyntaxException;
import java.util.Map.Entry;
import java.util.function.BooleanSupplier;

/**
 * @author mog
 * @author zubov
 * @version $Id$
 */
public class SlaveManagement extends CommandInterface {

    // SITE REMERGE stops waiting when the remerge and CRC queues have not changed for this long
    static final long REMERGE_DRAIN_NO_PROGRESS_MILLIS = 10 * 60 * 1000L;


    protected static final Logger logger = LogManager.getLogger(SlaveManagement.class);

    private ResourceBundle _bundle;

    public static void fillEnvWithSlaveStatus(Map<String, Object> env, SlaveStatus status) {
        env.put("disktotal", Bytes.formatBytes(status.getDiskSpaceCapacity()));
        env.put("diskfree", Bytes.formatBytes(status.getDiskSpaceAvailable()));
        env.put("diskused", Bytes.formatBytes(status.getDiskSpaceUsed()));
        try {
            env.put("slavesonline", "" + GlobalContext.getGlobalContext().getSlaveManager().getAvailableSlaves().size());
        } catch (NoAvailableSlaveException e) {
            env.put("slavesonline", "0");
        }
        env.put("slavestotal", "" + GlobalContext.getGlobalContext().getSlaveManager().getSlaves().size());

        if (status.getDiskSpaceCapacity() == 0) {
            env.put("diskfreepercent", "n/a");
            env.put("diskusedpercent", "n/a");
        } else {
            env.put("diskfreepercent", ((status.getDiskSpaceAvailable() * 100) / status.getDiskSpaceCapacity()) + "%");
            env.put("diskusedpercent", ((status.getDiskSpaceUsed() * 100) / status.getDiskSpaceCapacity()) + "%");
        }

        env.put("xfers", "" + status.getTransfers());
        env.put("xfersdn", "" + status.getTransfersSending());
        env.put("xfersup", "" + status.getTransfersReceiving());
        env.put("xfersdown", "" + status.getTransfersSending());

        env.put("throughput", Bytes.formatBytes(status.getThroughput()) + "/s");
        env.put("throughputup", Bytes.formatBytes(status.getThroughputReceiving()) + "/s");
        env.put("throughputdown", Bytes.formatBytes(status.getThroughputSending()) + "/s");
    }

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _bundle = cManager.getResourceBundle();

    }

    /**
     * Transfer direction the slave selection chain of the given type (up, down, jobup, jobdown) is used for.
     *
     * @throws ImproperUsageException if the type is not one of the chains
     */
    static char getDirection(String type) throws ImproperUsageException {
        if (type.equalsIgnoreCase("up") || type.equalsIgnoreCase("jobup")) {
            return Transfer.TRANSFER_RECEIVING_UPLOAD;
        } else if (type.equalsIgnoreCase("down") || type.equalsIgnoreCase("jobdown")) {
            return Transfer.TRANSFER_SENDING_DOWNLOAD;
        }
        throw new ImproperUsageException();
    }

    public CommandResponse doSITE_SLAVESELECT(CommandRequest request) throws ImproperUsageException {

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }
        String argument = request.getArgument();
        StringTokenizer arguments = new StringTokenizer(argument);
        if (!arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
        }
        String type = arguments.nextToken();
        if (!arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
        }
        String path = arguments.nextToken();
        if (!path.startsWith(VirtualFileSystem.separator)) {
            throw new ImproperUsageException();
        }
        char direction = getDirection(type);
        Collection<RemoteSlave> slaves;
        try {
            slaves = GlobalContext.getGlobalContext().getSlaveManager().getAvailableSlaves();
        } catch (NoAvailableSlaveException e1) {
            return StandardCommandManager.genericResponse("RESPONSE_530_SLAVE_UNAVAILABLE");
        }
        SlaveSelectionManager ssm;
        try {
            ssm = (SlaveSelectionManager) GlobalContext.getGlobalContext().getSlaveSelectionManager();
        } catch (ClassCastException e) {
            return new CommandResponse(500,
                    "You are attempting to test filter.SlaveSelectionManager yet you're using def.SlaveSelectionManager");
        }
        CommandResponse response = new CommandResponse(500, "***End of SlaveSelection output***");
        Collection<Filter> filters = ssm.getFilterChain(type).getFilters();
        ScoreChart sc = new ScoreChart(slaves);
        for (Filter filter : filters) {
            try {
                filter.process(sc, null, null, direction, new FileHandle(path), null);
            } catch (NoAvailableSlaveException ignored) {}
        }
        for (ScoreChart.SlaveScore ss : sc.getSlaveScores()) {
            response.addComment(ss.getRSlave().getName() + "=" + ss.getScore());
        }
        return response;
    }

    public CommandResponse doSITE_KICKSLAVE(CommandRequest request) {
        Session session = request.getSession();

        if (!request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        RemoteSlave rslave;

        try {
            rslave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(request.getArgument());
        } catch (ObjectNotFoundException e) {
            return new CommandResponse(200, "No such slave");
        }

        if (!rslave.isOnline()) {
            return new CommandResponse(200, "Slave is already offline");
        }

        rslave.setOffline("Slave kicked by " +
                session.getUserNull(request.getUser()).getName());

        return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
    }

    /**
     * The name prefix SITE SLAVES lists, or "all".
     * "MORE" is the option that adds the address and versions, not a name prefix: it lists the same
     * slaves as SITE SLAVES without argument (it used to look for slaves named "more*" and found none).
     *
     * @param argument      the command argument, or null
     * @param defaultOutput default.slave.output from master.conf, or null
     */
    static String slaveFilter(String argument, String defaultOutput) {
        if (argument != null && !argument.equalsIgnoreCase("more")) {
            return argument.toLowerCase();
        }
        return defaultOutput != null ? defaultOutput : "all";
    }

    /**
     * Lists all slaves used by the master
     * USAGE: SITE SLAVES
     */
    public CommandResponse doSITE_SLAVES(CommandRequest request) {
        boolean showMore = request.hasArgument() &&
                (request.getArgument().equalsIgnoreCase("more"));

        Collection<RemoteSlave> slaves = GlobalContext.getGlobalContext().getSlaveManager().getSlaves();
        CommandResponse response = new CommandResponse(200, "OK, " + slaves.size() + " slaves listed.");

        String slavestofind = GlobalContext.getConfig().getMainProperties().getProperty("default.slave.output");
        int slavesFound = 0;
        String slave = slaveFilter(request.hasArgument() ? request.getArgument() : null, slavestofind);

        for (RemoteSlave rslave : GlobalContext.getGlobalContext().getSlaveManager().getSlaves()) {
            String name = rslave.getName().toLowerCase();

            if ((!name.startsWith(slave)) && (!slave.equals("all"))) {
                continue;
            }

            response = addSlaveStatus(request, response, showMore, rslave);
            slavesFound = slavesFound + 1;
        }

        if (slavesFound == 0) {
            response.addComment(request.getSession().jprintf(_bundle, "slave.none", null, request.getUser()));
        }
        return response;
    }

    public CommandResponse doSlave(CommandRequest request) throws ImproperUsageException {
        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        boolean showMore = false;
        StringTokenizer arguments = new StringTokenizer(request.getArgument());
        String slaveName = arguments.nextToken();
        RemoteSlave rslave;
        try {
            rslave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(slaveName);
        } catch (ObjectNotFoundException e) {
            Map<String, Object> env = new HashMap<>();
            env.put("slavename", slaveName);
            response.addComment(request.getSession().jprintf(_bundle, "slave.notfound", env, request.getUser()));
            return response;
        }
        if (arguments.hasMoreTokens()) {
            String option = arguments.nextToken();
            if (option.equalsIgnoreCase("more")) {
                showMore = true;
            } else if (option.equalsIgnoreCase("queues")) {
                Map<String, Object> env = new HashMap<>();
                env.put("slavename", slaveName);
                env.put("renamesize", rslave.getRenameQueue().size());
                env.put("remergesize", rslave.getRemergeQueue().size());
                env.put("remergecrcsize", rslave.getCRCQueue().size());
                response.addComment(request.getSession().jprintf(_bundle,
                        "slave.queues", env, request.getUser()));
                return response;
            } else {
                throw new ImproperUsageException();
            }
        }
        if (arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
        }
        return addSlaveStatus(request, response, showMore, rslave);
    }

    private CommandResponse addSlaveStatus(CommandRequest request, CommandResponse response, boolean showMore, RemoteSlave rslave) {
        Session session = request.getSession();
        if (showMore) {
            response.addComment(rslave.moreInfo());
        }

        Map<String, Object> env = new HashMap<>();
        env.put("slavename", rslave.getName());
        // Not used by the default themes, available to custom slave.online/offline/remerging lines
        env.put("slaveversion", rslave.getReportedVersion());
        env.put("slavejava", rslave.getReportedJava());
        try {
            env.put("slaveip", rslave.getPASVIP());
        } catch (SlaveUnavailableException e) {
            env.put("slaveip", "OFFLINE");
        }
        // where slaveip comes from: "pasv_addr", "bind.data.ip of the slave" or "address the slave connected from"
        env.put("slaveipsource", rslave.getPassiveAddressSource());

        if (rslave.isOnline()) {
            if (!rslave.isAvailable()) {
                response.addComment(session.jprintf(_bundle, "slave.remerging", env, request.getUser()));
            } else {
                try {
                    SlaveStatus status = rslave.getSlaveStatus();
                    fillEnvWithSlaveStatus(env, status);
                    env.put("status", rslave.isRemerging() ? "REMERGING" : "ONLINE");
                    response.addComment(session.jprintf(_bundle, "slave.online", env, request.getUser()));
                } catch (SlaveUnavailableException e) {
                    // should never happen since we tested slave status w/ isOnline and isAvaiable.
                    throw new RuntimeException("There's a bug somewhere in the code, the slave was available now it isn't.", e);
                }
            }
        } else {
            response.addComment(session.jprintf(_bundle, "slave.offline", env, request.getUser()));
        }
        return response;
    }

    public CommandResponse doSITE_REMERGE(CommandRequest request) {
        if (!request.hasArgument()) {
            return StandardCommandManager.genericResponse("RESPONSE_501_SYNTAX_ERROR");
        }

        RemoteSlave rslave;

        try {
            rslave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(request.getArgument());
        } catch (ObjectNotFoundException e) {
            return new CommandResponse(200, "No such slave");
        }

        if (!rslave.isAvailable()) {
            return new CommandResponse(200,
                    "Slave is still merging from initial connect");
        }

        if (rslave.isRemerging()) {
            return new CommandResponse(200,
                    "Slave is still remerging by a previous remerge command");
        }

        rslave.setRemerging(true);
        // the remerge runs on this connection: if the slave reconnects meanwhile, a failure must not drop the new one
        long generation = rslave.getConnectionGeneration();
        try {
            rslave.fetchResponse(SlaveManager.getBasicIssuer().issueRemergeToSlave(rslave,
                    request.getCurrentDirectory().getPath(), false, 0L, 0L, false), 0, generation);
        } catch (RemoteIOException e) {
            rslave.setOffline("IOException during remerge()", generation);

            return new CommandResponse(200, "IOException during remerge()");
        } catch (SlaveUnavailableException e) {
            rslave.setOffline("Slave Unavailable during remerge()", generation);

            return new CommandResponse(200, "Slave Unavailable during remerge()");
        }

        // set remerge and crc threads to status finished so that threads may terminate cleanly
        rslave.setCRCThreadFinished();
        rslave.putRemergeQueue(new RemergeMessage(rslave));

        // Wait for remerge and crc queues to drain (stops early if the slave goes offline or reconnects,
        // or when the queues make no progress for REMERGE_DRAIN_NO_PROGRESS_MILLIS)
        boolean drained = waitForRemergeQueuesToDrain(rslave.getRemergeQueue(), rslave.getCRCQueue(),
                () -> rslave.isOnline() && rslave.getConnectionGeneration() == generation, 500L,
                REMERGE_DRAIN_NO_PROGRESS_MILLIS);
        if (!drained) {
            if (!rslave.isOnline() || rslave.getConnectionGeneration() != generation) {
                // The slave went offline or reconnected: the remerge state now belongs to the new connection
                // (its initial remerge sets remerging itself), so leave the flag and the resume alone.
                return new CommandResponse(200, "Remerge stopped: the slave went offline or reconnected");
            }
            // Interrupted, or the queues stopped draining (for example a dead CRC thread): give up so that a
            // later SITE REMERGE is possible, and say so instead of reporting success.
            rslave.setRemerging(false);
            return new CommandResponse(200, "Remerge did not finish: the remerge or CRC queue made no progress");
        }

        if (rslave._remergePaused.get()) {
            String message = "Remerge was paused on slave after completion, issuing resume so not to break manual remerges";
            GlobalContext.getEventService().publishAsync(new SlaveEvent("MSGSLAVE", message, rslave));
            try {
                SlaveManager.getBasicIssuer().issueRemergeResumeToSlave(rslave);
                rslave._remergePaused.set(false);
            } catch (SlaveUnavailableException e) {
                rslave.setOffline("Slave Unavailable during remerge()", generation);
                return new CommandResponse(200, "Slave Unavailable during remerge()");
            }
        }

        String message = ("Remerge queueprocess finished");
        GlobalContext.getEventService().publishAsync(new SlaveEvent("MSGSLAVE", message, rslave));
        rslave.setRemerging(false);

        return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
    }

    /**
     * Blocks until both queues are empty.
     *
     * @param stillCurrent returns false once waiting no longer makes sense (slave offline or reconnected)
     * @return true if both queues drained, false if stopped early (no longer current, or interrupted;
     * the interrupt flag is restored in that case). Queues that are empty because the slave went offline, which
     * clears them, did not drain.
     */
    static boolean waitForRemergeQueuesToDrain(Queue<?> remerge, Queue<?> crc, BooleanSupplier stillCurrent,
                                               long pollMillis) {
        return waitForRemergeQueuesToDrain(remerge, crc, stillCurrent, pollMillis, 0L);
    }

    /**
     * @param noProgressMillis give up (return false) when the total size of both queues has not changed for
     *                         this long; 0 waits as long as the slave stays current
     * @return true when both queues are empty, false when the slave is no longer current, the thread was
     * interrupted or the queues made no progress for noProgressMillis
     */
    static boolean waitForRemergeQueuesToDrain(Queue<?> remerge, Queue<?> crc, BooleanSupplier stillCurrent,
                                               long pollMillis, long noProgressMillis) {
        int last = -1;
        long lastProgress = System.currentTimeMillis();
        while (!remerge.isEmpty() || !crc.isEmpty()) {
            if (!stillCurrent.getAsBoolean()) {
                return false;
            }
            int size = remerge.size() + crc.size();
            long now = System.currentTimeMillis();
            // a processed directory can add many files to the CRC queue: a growing total is progress too
            if (size != last) {
                last = size;
                lastProgress = now;
            } else if (noProgressMillis > 0 && now - lastProgress >= noProgressMillis) {
                logger.warn("Remerge queues made no progress for {} ms ({} entries left), giving up the wait",
                        noProgressMillis, size);
                return false;
            }
            try {
                Thread.sleep(pollMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return stillCurrent.getAsBoolean();
    }

    /**
     * The value SITE SLAVE name SET pasv_addr6 stores: an IPv6 address literal, in short form.
     *
     * @return null when the value is refused: an IPv4 address, an IPv4-mapped address (::ffff:a.b.c.d,
     * which Java turns into IPv4), a host name, anything else that is not an IPv6 literal, or an address
     * no client can connect to (see {@link PassiveAddresses#unusableReason})
     */
    static String pasvAddr6Value(String value) {
        InetAddress address6 = PassiveAddresses.parsePasvAddr6(value);
        return address6 == null ? null : InetAddressUtils.toShortString(address6);
    }

    /**
     * The theme variables of the SITE SLAVE name lines about the passive addresses of an online slave.
     *
     * @param advertised the address passive transfers give clients: pasv_addr, or the address the slave
     *                   connected from when pasv_addr is unset
     * @param pasvAddr   pasv_addr, null when unset
     * @param pasvAddr6  pasv_addr6, null when unset
     * @return slaveip and slaveipsource (line slave.pasvaddr), and slaveip6 (line slave.pasvaddr6) only when
     * pasv_addr6 is set to a usable IPv6 address: IPv6 clients using EPSV ADDRESS are given that one
     */
    static Map<String, Object> passiveAddressEnv(String advertised, String pasvAddr, String pasvAddr6) {
        Map<String, Object> env = new HashMap<>();
        env.put("slaveip", advertised);
        env.put("slaveipsource", PasvAddrWarning.advertisedAddressSource(pasvAddr));
        String address6 = pasvAddr6Value(pasvAddr6);
        if (address6 != null) {
            env.put("slaveip6", address6);
        }
        return env;
    }

    /**
     * Usage: site slave slavename [set,addmask,delmask]
     *
     * @throws ImproperUsageException Thrown when the command is invoked with incorrect instructions
     */
    public CommandResponse doSITE_SLAVE(CommandRequest request) throws ImproperUsageException {
        Session session = request.getSession();

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        Map<String, Object> env = new HashMap<>();

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }

        String argument = request.getArgument();
        StringTokenizer arguments = new StringTokenizer(argument);

        if (!arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
        }

        String slavename = arguments.nextToken();
        env.put("slavename", slavename);

        RemoteSlave rslave;

        try {
            rslave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(slavename);
        } catch (ObjectNotFoundException e) {
            response.addComment(session.jprintf(_bundle,
                    "slave.notfound", env, request.getUser()));

            return response;
        }

        if (!arguments.hasMoreTokens()) {
            if (!rslave.getMasks().isEmpty()) {
                env.put("masks", rslave.getMasks());
                response.addComment(session.jprintf(_bundle,
                        "slave.masks", env, request.getUser()));
            }

            response.addComment(session.jprintf(_bundle,
                    "slave.data.header", request.getUser()));

            Map<Object, Object> props = rslave.getProperties();

            for (Entry<Object, Object> entry : props.entrySet()) {
                env.put("key", entry.getKey());
                env.put("value", entry.getValue());
                response.addComment(session.jprintf(_bundle,
                        "slave.data", env, request.getUser()));
            }

            // The addresses given to clients and where they come from (SITE SLAVE is an FTP command only)
            if (rslave.isOnline()) {
                try {
                    Map<String, Object> passive = passiveAddressEnv(rslave.getPASVIP(),
                            rslave.getProperty(PasvAddrWarning.PASV_ADDR, null),
                            rslave.getProperty(PassiveAddresses.PASV_ADDR6, null));
                    env.putAll(passive);
                    env.put("slaveipsource", rslave.getPassiveAddressSource());
                    response.addComment(session.jprintf(_bundle, "slave.pasvaddr", env, request.getUser()));
                    if (passive.containsKey("slaveip6")) {
                        response.addComment(session.jprintf(_bundle, "slave.pasvaddr6", env, request.getUser()));
                    }
                    SlaveDataAddresses data = rslave.getDataAddresses();
                    if (data != null) {
                        env.put("slavedataip", data.toText());
                        response.addComment(session.jprintf(_bundle, "slave.dataip", env, request.getUser()));
                    }
                } catch (SlaveUnavailableException e) {
                    // went offline meanwhile: nothing to show
                }
            }

            return response;
        }

        String command = arguments.nextToken();

        if (command.equalsIgnoreCase("set")) {
            if (arguments.countTokens() != 2) {
                throw new ImproperUsageException();
            }

            String key = arguments.nextToken();
            String value = arguments.nextToken();
            boolean fingerprint = key.equalsIgnoreCase(SlaveCertificatePin.PROPERTY);
            if (fingerprint) {
                String canonical = SlaveCertificatePin.canonical(value);
                if (canonical == null) {
                    response.addComment("Invalid fingerprint " + value + ": expected SHA256: followed by 64 hex "
                            + "characters (colons allowed), as logged by the master when the slave connects");
                    return response;
                }
                key = SlaveCertificatePin.PROPERTY;
                value = canonical;
            }
            if (key.equalsIgnoreCase(PassiveAddresses.PASV_ADDR6)) {
                // an IPv6 literal only: a wrong value is refused now, not ignored later at PASV time
                String address6 = pasvAddr6Value(value);
                if (address6 == null) {
                    InetAddress literal = PassiveAddresses.parseIpv6Literal(value);
                    String why = literal == null ? null : PassiveAddresses.unusableReason(literal);
                    response.addComment("Invalid " + PassiveAddresses.PASV_ADDR6 + " " + value
                            + (why == null ? ": expected an IPv6 address, such as 2001:db8::5"
                            : ": " + why + " can't be reached by a client, expected an IPv6 address such as 2001:db8::5"));
                    return response;
                }
                key = PassiveAddresses.PASV_ADDR6;
                value = address6;
            }
            rslave.setProperty(key, value);
            env.put("key", key);
            env.put("value", value);
            response.addComment(session.jprintf(_bundle,
                    "slave.set.success", env, request.getUser()));

            if (fingerprint) {
                SlaveCertificatePin.Result result = rslave.verifyConnectedCertificate();
                if (result == SlaveCertificatePin.Result.ACCEPTED) {
                    response.addComment("Slave " + rslave.getName()
                            + " is online and its current certificate matches the pinned fingerprint");
                } else if (result != null) {
                    response.addComment("Slave " + rslave.getName() + " was disconnected: its current connection "
                            + (result == SlaveCertificatePin.Result.NO_CERTIFICATE
                            ? "has no client certificate" : "uses another certificate")
                            + ". It will only be accepted again with the pinned certificate");
                }
            }

            return response;
        } else if (command.equalsIgnoreCase("unset")) {
            if (arguments.countTokens() != 1) {
                throw new ImproperUsageException();
            }

            String key = arguments.nextToken();
            env.put("key", key);
            String value;
            try {
                value = rslave.removeProperty(key);
            } catch (KeyNotFoundException e) {
                response.addComment(session.jprintf(_bundle,
                        "slave.unset.failure", env, request.getUser()));
                return response;
            }
            env.put("value", value);
            response.addComment(session.jprintf(_bundle,
                    "slave.unset.success", env, request.getUser()));
            return response;
        } else if (command.equalsIgnoreCase("addmask")) {
            if (arguments.countTokens() != 1) {
                throw new ImproperUsageException();
            }

            String mask = arguments.nextToken();
            env.put("mask", mask);
            try {
                rslave.addMask(mask);
                response.addComment(session.jprintf(_bundle,
                        "slave.addmask.success", env, request.getUser()));
                return response;
            } catch (DuplicateElementException e) {
                response = new CommandResponse(501, session.jprintf(_bundle,
                        "slave.addmask.dupe", env, request.getUser()));
                return response;
            } catch (PatternSyntaxException e) {
                return new CommandResponse(501, "Invalid IP mask, not added: " + mask);
            }
        } else if (command.equalsIgnoreCase("delmask")) {
            if (arguments.countTokens() != 1) {
                throw new ImproperUsageException();
            }

            String mask = arguments.nextToken();
            env.put("mask", mask);

            if (rslave.removeMask(mask)) {
                return new CommandResponse(200, session.jprintf(_bundle,
                        "slave.delmask.success", env, request.getUser()));
            }
            return new CommandResponse(501, session.jprintf(_bundle,
                    "slave.delmask.failed", env, request.getUser()));
        } else if (command.equalsIgnoreCase("shutdown")) {
            rslave.shutdown();
            return StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        } else if (command.equalsIgnoreCase("queues")) {
            env.put("renamesize", rslave.getRenameQueue().size());
            env.put("remergesize", rslave.getRemergeQueue().size());
            env.put("remergecrcsize", rslave.getCRCQueue().size());
            response.addComment(session.jprintf(_bundle,
                    "slave.queues", env, request.getUser()));
            return response;
        }
        throw new ImproperUsageException();
    }

    public CommandResponse doSITE_DELSLAVE(CommandRequest request) throws ImproperUsageException {
        Session session = request.getSession();

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        Map<String, Object> env = new HashMap<>();

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }

        String argument = request.getArgument();
        StringTokenizer arguments = new StringTokenizer(argument);

        if (!arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
        }

        String slavename = arguments.nextToken();
        env.put("slavename", slavename);

        try {
            GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(slavename);
        } catch (ObjectNotFoundException e) {
            response.addComment(session.jprintf(_bundle, "delslave.notfound", env, request.getUser()));

            return response;
        }

        GlobalContext.getGlobalContext().getSlaveManager().delSlave(slavename);
        response.addComment(session.jprintf(_bundle, "delslave.success", env, request.getUser()));

        // We try to reload the SlaveSelectionManager here to make sure it knows of the new slave
        try {
            GlobalContext.getGlobalContext().getSlaveSelectionManager().reload();
        } catch(IOException e) {
            logger.error("While removing a slave we reloaded the SlaveSelectionManager, however we trapped an exception");
            logger.error(e.getStackTrace());
            response.addComment("We received an Exception during reload of SlaveSelectionManager, this is unexpected and needs investigation");
        }

        return response;
    }

    public CommandResponse doSITE_ADDSLAVE(CommandRequest request) throws ImproperUsageException {
        Session session = request.getSession();

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        Map<String, Object> env = new HashMap<>();

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }

        StringTokenizer arguments = new StringTokenizer(request.getArgument());

        if (!arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
        }

        String slavename = arguments.nextToken();
        env.put("slavename", slavename);

        if (arguments.hasMoreTokens()) {
            throw new ImproperUsageException();
            // only one argument
        }

        if (!SlaveManager.isValidSlaveName(slavename)) {
            return new CommandResponse(501, "Invalid slave name, use letters, digits, '.', '_' and '-'"
                    + " (not starting with '.'), at most 128 characters");
        }

        try {
            GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave(slavename);
            return new CommandResponse(501, session.jprintf(_bundle, "addslave.exists", request.getUser()));
        } catch (ObjectNotFoundException ignored) {}

        GlobalContext.getGlobalContext().getSlaveManager().newSlave(slavename);
        // We try to reload the SlaveSelectionManager here to make sure it knows of the new slave
        try {
            GlobalContext.getGlobalContext().getSlaveSelectionManager().reload();
        } catch(IOException e) {
            logger.error("While adding a new slave we reloaded the SlaveSelectionManager, however we trapped an exception");
            logger.error(e.getStackTrace());
            response.addComment("We received an Exception during reload of SlaveSelectionManager, this is unexpected and needs investigation");
        }
        response.addComment(session.jprintf(_bundle, "addslave.success", env, request.getUser()));

        return response;
    }

    public CommandResponse doDiskfree(CommandRequest request) throws ImproperUsageException {
        if (request.hasArgument()) {
            throw new ImproperUsageException();
        }
        Map<String, Object> env = new HashMap<>();
        SlaveStatus status = GlobalContext.getGlobalContext().getSlaveManager().getAllStatus();
        fillEnvWithSlaveStatus(env, status);
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        response.addComment(request.getSession().jprintf(_bundle, "diskfree", env, request.getUser()));
        return response;
    }


    public CommandResponse doRemergequeue(CommandRequest request) throws ImproperUsageException {
        String slavesToFind = GlobalContext.getConfig().getMainProperties().getProperty("default.slave.output");
        String slave = "all";
        if (request.hasArgument()) {
            slave = request.getArgument().toLowerCase();
        } else if (slavesToFind != null) {
            slave = slavesToFind;
        }

        ArrayList<String> arr = new ArrayList<>();

        for (RemoteSlave rslave : GlobalContext.getGlobalContext().getSlaveManager().getSlaves()) {
            String name = rslave.getName().toLowerCase();

            if ((!name.startsWith(slave)) && (!slave.equals("all"))) {
                continue;
            }

            int renameSize = rslave.getRenameQueue().size();
            int remergeSize = rslave.getRemergeQueue().size();
            int remergeCRCSize = rslave.getCRCQueue().size();
            if (!rslave.isOnline()) {
                arr.add(rslave.getName() + " is offline");
            } else if (!rslave.isRemerging()) {
                arr.add(rslave.getName() + " is online and not remerging");
            } else if (renameSize > 0 || remergeSize > 0 || remergeCRCSize > 0) {
                Map<String, Object> env = new HashMap<>();
                env.put("slavename", rslave.getName());
                env.put("renamesize", rslave.getRenameQueue().size());
                env.put("remergesize", rslave.getRemergeQueue().size());
                env.put("remergecrcsize", rslave.getCRCQueue().size());
                arr.add((request.getSession().jprintf(_bundle,
                        "slave.queues", env, request.getUser())));
            } else {
                arr.add(rslave.getName() + " remergequeue size is 0 but remerge is ongoing");
            }
        }
        arr.add("Total commit:" + CommitManager.getCommitManager().getQueueSize());

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        for (String str : arr) {
            response.addComment(str);
        }

        return response;
    }

}

