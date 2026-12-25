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
package org.drftpd.slave.protocol;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.extensibility.ServiceTypes;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.protocol.HandshakeWrapper;
import org.drftpd.common.protocol.ProtocolException;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.common.util.Version;
import org.drftpd.slave.Slave;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.util.*;
import java.util.Map.Entry;
import java.util.stream.Collectors;

/**
 * SlaveProtocolCentral handles the load of all connected Handlers.<br>
 * These handlers represent a pluggable way of implementing different kind of
 * operations between Master and Slave.
 *
 * @author fr0w
 * @version $Id$
 */
public class SlaveProtocolCentral {
    private static final Logger logger = LogManager.getLogger(SlaveProtocolCentral.class);
    /**
     * Suffix of the message of the exception returned for a command without handler.
     * Do not change it: the master relies on it to detect slaves that predate a command (e.g. "sysinfo").
     */
    public static final String OPERATION_NOT_SUPPORTED = " - Operation Not Supported";
    private static final Class<?>[] CONSTRUCTORPARMS = {SlaveProtocolCentral.class};
    private static final Class<?>[] METHODPARMS = {AsyncCommandArgument.class};
    public Map<String, HandlerWrapper> _handlersMap;
    public List<String> _protocols;
    private final Slave _slave;

    /**
     * Instantiate the Central and load all connected handlers.
     *
     * @param slave
     */
    public SlaveProtocolCentral(Slave slave) {
        _slave = slave;
        loadHandlers();
    }

    private static String decapitalize(String string) {
        if (string == null || string.length() == 0) {
            return string;
        }

        char[] c = string.toCharArray();
        c[0] = Character.toLowerCase(c[0]);

        return new String(c);
    }

    /**
     * Whenever the Slave connects to the master, it receives a List containing all ProtocolExtensions loaded by master.<br>
     * Slave will iterate through this List, checking if the requested extension is also loaded by the slave.<br>
     * After the checking is done, Slave writes a {@link HandlerWrapper} to the socket and let master handles the rest.
     *
     * @see HandshakeWrapper
     */
    @SuppressWarnings("unchecked")
    public void handshakeWithMaster() {
        HandshakeWrapper hw = new HandshakeWrapper();
        hw.setPluginStatus(true);
        hw.setVersions(Version.getVersion(), Version.getCommit(), System.getProperty("java.version"));
        hw.setDataAddresses(dataAddresses(getSlaveObject().getDataBindIPs()));

        try {
            // reading the plugin list from the socket
            Object o = getSlaveObject().readFromMaster();

            if (o instanceof AsyncCommandArgument) {
                AsyncCommandArgument ac = (AsyncCommandArgument) o;
                throw new RuntimeException("Master refused the connection (" + ac.getArgs() + "), check the master log for the reason");
            }

            List<String> protocols = (List<String>) o;
            for (String protocol : protocols) {
                logger.debug("Checking availability for: {}", protocol);

                if (!_protocols.contains(protocol)) {
                    logger.error("{} not found, error!", protocol);
                    hw.setPluginStatus(false);
                    hw.setException(new ProtocolException(protocol + " was not found."));
                    break;
                }

                logger.debug("{} is available.", protocol);
            }
        } catch (Exception e) {
            logger.error("Exception during protocol handshake", e);
            hw.setException(new ProtocolException(e));
            hw.setPluginStatus(false);
        }

        try {
            getSlaveObject().getOutputStream().writeObject(hw);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        if (!hw.pluginStatus()) {
            // the master drops the connection on a failed handshake, stop now instead of going online on it
            throw new RuntimeException("Protocol handshake with the master failed, see the error above, Slave stopping");
        }
    }

    /**
     * What the slave tells the master about its passive listeners: the addresses of bind.data.ip, which the master
     * gives to clients when the slave has no pasv_addr (RFC 0008 phase 2). Null, so nothing changes, when
     * bind.data.ip is unset (bind.ip is not sent), or when it means all interfaces ({@code *}, 0.0.0.0, ::).
     */
    static String dataAddresses(BindAddressList addresses) {
        if (!"bind.data.ip".equals(addresses.getKey()) || addresses.isAllInterfaces()
                || addresses.first().isAnyLocalAddress()) {
            return null;
        }
        List<InetAddress> list = addresses.getAddresses();
        if (list.size() > HandshakeWrapper.MAX_DATA_ADDRESSES) {
            logger.warn("bind.data.ip has {} addresses, only the first {} are sent to the master", list.size(),
                    HandshakeWrapper.MAX_DATA_ADDRESSES);
            list = list.subList(0, HandshakeWrapper.MAX_DATA_ADDRESSES);
        }
        return list.stream().map(InetAddressUtils::toShortString).collect(Collectors.joining(","));
    }

    /**
     * Loads all connected Handlers and make them available for later usage.
     */
    private void loadHandlers() {
        HashMap<String, HandlerWrapper> handlers = new HashMap<>();
        ArrayList<String> protocols = new ArrayList<>();

        Set<Class<? extends AbstractHandler>> aHandlers = ServiceTypes.find(AbstractHandler.class);
        List<Class<? extends AbstractHandler>> handlersProtocols = aHandlers.stream()
                .filter(aClass -> !Modifier.isAbstract(aClass.getModifiers())).collect(Collectors.toList());
        for (Class<? extends AbstractHandler> handlerClass : handlersProtocols) {
            // one try per handler: a handler that fails must not take the other ones with it
            try {
                AbstractHandler abstractHandler = handlerClass.getConstructor(this.getClass()).newInstance(this);
                List<Method> handlerMethods = Arrays.stream(handlerClass.getMethods()).filter(method -> method.getName().startsWith("handle")).collect(Collectors.toList());
                for (Method handlerMethod : handlerMethods) {
                    String name = decapitalize(handlerMethod.getName().substring("handle".length()));
                    String protocolName = abstractHandler.getProtocolName();
                    if (!protocols.contains(protocolName)) {
                        protocols.add(protocolName);
                    }
                    handlers.put(name, new HandlerWrapper(abstractHandler, handlerMethod));
                }
            } catch (Exception | LinkageError e) {
                logger.error("Failed to load the handler {}, the other handlers are not affected. If the master"
                        + " uses its protocol, it will refuse this slave", handlerClass.getName(), e);
            }
        }

        _handlersMap = Collections.unmodifiableMap(handlers);
        _protocols = Collections.unmodifiableList(protocols);

        for (String s : _protocols) {
            logger.debug("Loaded protocol extension: {}", s);
        }

        dumpHandlers();
    }

    private void dumpHandlers() {
        for (Entry<String, HandlerWrapper> entry : _handlersMap.entrySet()) {
            HandlerWrapper hw = entry.getValue();
            logger.debug("Handler for: {} -> {}.{}", entry.getKey(), hw.getAsyncHandler().getClass().getCanonicalName(), hw.getMethod().getName());
        }
    }

    public Slave getSlaveObject() {
        return _slave;
    }

    public AsyncResponse handleCommand(AsyncCommandArgument ac) {
        HandlerWrapper wrapper = _handlersMap.get(ac.getName());

        if (wrapper == null) {
            return new AsyncResponseException(ac.getIndex(), new Exception(ac.getName() + OPERATION_NOT_SUPPORTED));
        }

        Method m = wrapper.getMethod();
        AbstractHandler ah = wrapper.getAsyncHandler();
        AsyncResponse ar;

        try {
            logger.debug("Invoking {} with parameters {}", m.toGenericString(), ac.toString());
            ar = (AsyncResponse) m.invoke(ah, new Object[]{ac});
        } catch (Exception e) {
            logger.error("Invokation for {} failed due to: {}", m.toGenericString(), e.getCause(), e);
            return new AsyncResponseException(ac.getIndex(), new Exception("Unable to invoke the proper handler", e));
        }

        return ar;
    }
}
