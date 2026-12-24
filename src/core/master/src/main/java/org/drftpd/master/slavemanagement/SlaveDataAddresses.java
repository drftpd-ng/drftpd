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
package org.drftpd.master.slavemanagement;

import org.drftpd.common.network.InetAddressUtils;
import org.drftpd.common.protocol.HandshakeWrapper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * The addresses of bind.data.ip that a slave sent in its handshake, used as the default address for passive transfers
 * when the slave has no pasv_addr (docs/rfc/0008-bind-addresses-per-role.md, phase 2 and open question 6).
 * <p>
 * In each family only the first address counts: it is the one the slave's passive listener uses. It is given to clients
 * unless it is not public (see {@link PasvAddrWarning#nonPublicKind}) and
 * <ul>
 * <li>the slave connected from a public address: it is behind a NAT, and clients reach it at that address; or</li>
 * <li>it is a loopback address and the slave did not connect from one: nobody else can reach it.</li>
 * </ul>
 */
public final class SlaveDataAddresses {

    private final List<InetAddress> _addresses;

    private SlaveDataAddresses(List<InetAddress> addresses) {
        _addresses = List.copyOf(addresses);
    }

    /**
     * Reads what a slave sent. It comes from another host, so it is checked strictly: only a few IP address literals
     * are accepted, and no name is ever looked up.
     *
     * @param text {@link HandshakeWrapper#getDataAddresses()}
     * @return the addresses, or null when the slave sent none
     * @throws IllegalArgumentException when anything is wrong; the message does not repeat the text of the slave
     */
    static SlaveDataAddresses parse(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        if (text.length() > HandshakeWrapper.MAX_DATA_ADDRESSES_LENGTH) {
            throw new IllegalArgumentException("the list is too long");
        }
        String[] entries = text.split(",", -1);
        if (entries.length > HandshakeWrapper.MAX_DATA_ADDRESSES) {
            throw new IllegalArgumentException("more than " + HandshakeWrapper.MAX_DATA_ADDRESSES + " addresses");
        }
        List<InetAddress> addresses = new ArrayList<>();
        for (int i = 0; i < entries.length; i++) {
            InetAddress address;
            try {
                address = InetAddressUtils.parseLiteral(entries[i]);
            } catch (IllegalArgumentException e) {
                // the message of e holds the text of the slave
                throw new IllegalArgumentException("entry " + (i + 1) + " is not an IP address");
            }
            if (!isUsable(address)) {
                throw new IllegalArgumentException("entry " + (i + 1) + " is not an address a client can connect to");
            }
            addresses.add(address);
        }
        return new SlaveDataAddresses(addresses);
    }

    private static boolean isUsable(InetAddress address) {
        if (address instanceof Inet4Address) {
            int first = address.getAddress()[0] & 0xff;
            // 0.0.0.0/8, multicast, reserved and broadcast
            return first != 0 && first < 224;
        }
        return PassiveAddresses.unusableReason(address) == null;
    }

    /** @return whether the list has an address of the family, used or not */
    boolean hasFamily(int family) {
        return first(family) != null;
    }

    private InetAddress first(int family) {
        for (InetAddress a : _addresses) {
            if (InetAddressUtils.getAddressFamily(a) == family) {
                return a;
            }
        }
        return null;
    }

    /**
     * @param family        {@link InetAddressUtils#AF_INET} or AF_INET6
     * @param connectedFrom the address the slave connected from
     * @return the address of that family clients can be given, or null
     */
    InetAddress advertised(int family, InetAddress connectedFrom) {
        InetAddress address = first(family);
        return address != null && isReachable(address, connectedFrom) ? address : null;
    }

    private static boolean isReachable(InetAddress address, InetAddress connectedFrom) {
        if (PasvAddrWarning.nonPublicKind(address) == null) {
            return true;
        }
        if (PasvAddrWarning.nonPublicKind(connectedFrom) == null) {
            return false;
        }
        return !address.isLoopbackAddress() || PasvAddrWarning.unmapIPv4(connectedFrom).isLoopbackAddress();
    }

    /**
     * The address used where only one is possible (transfers between slaves, SITE SLAVE): the one of the family the
     * slave connected with. Only when bind.data.ip has none of that family, where the slave can't listen then, the other
     * one. An address behind a NAT is no reason to change the family: the connection address works as before.
     *
     * @param hasPasvAddr6 whether pasv_addr6 is set: it is the IPv6 address then, not the one of bind.data.ip
     * @return the address, or null to use the one the slave connected from
     */
    InetAddress primary(InetAddress connectedFrom, boolean hasPasvAddr6) {
        int own = InetAddressUtils.getAddressFamily(connectedFrom);
        int family = hasFamily(own) ? own
                : own == InetAddressUtils.AF_INET6 ? InetAddressUtils.AF_INET : InetAddressUtils.AF_INET6;
        if (family == InetAddressUtils.AF_INET6 && hasPasvAddr6) {
            return null;
        }
        return advertised(family, connectedFrom);
    }

    /** The families where pasv_addr6 does not already give the address. */
    private static int[] families(String pasvAddr6) {
        return PassiveAddresses.parsePasvAddr6(pasvAddr6) != null ? new int[]{InetAddressUtils.AF_INET}
                : new int[]{InetAddressUtils.AF_INET, InetAddressUtils.AF_INET6};
    }

    /** One message for each family where the address of bind.data.ip is not given to clients. */
    List<String> notUsed(String slaveName, InetAddress connectedFrom, String pasvAddr6) {
        List<String> messages = new ArrayList<>();
        for (int family : families(pasvAddr6)) {
            InetAddress data = first(family);
            if (data != null && !isReachable(data, connectedFrom)) {
                messages.add("Slave " + slaveName + " has " + InetAddressUtils.toShortString(data) + " in bind.data.ip,"
                        + " a " + PasvAddrWarning.nonPublicKind(data) + " address, but it connected from "
                        + InetAddressUtils.toShortString(connectedFrom) + ": clients are not given the address of"
                        + " bind.data.ip. To choose the address yourself: SITE SLAVE " + slaveName
                        + " SET pasv_addr <address>");
            }
        }
        return messages;
    }

    /** One warning for each address given to clients, without pasv_addr, that is not public. */
    List<String> warnings(String slaveName, InetAddress connectedFrom, String pasvAddr6) {
        List<String> messages = new ArrayList<>();
        PassiveAddresses given = PassiveAddresses.resolve(connectedFrom, this, pasvAddr6);
        for (int family : families(pasvAddr6)) {
            InetAddress address = given.forFamily(family);
            String warning = address == null ? null : address.equals(advertised(family, connectedFrom))
                    ? PasvAddrWarning.dataAddressWarning(slaveName, address)
                    : PasvAddrWarning.warning(slaveName, null, address);
            if (warning != null) {
                messages.add(warning);
            }
        }
        return messages;
    }

    /** @return the addresses as text, comma-separated, IPv6 in the short form */
    public String toText() {
        return String.join(", ", _addresses.stream().map(InetAddressUtils::toShortString).toList());
    }

    @Override
    public String toString() {
        return "bind.data.ip=" + toText();
    }
}
