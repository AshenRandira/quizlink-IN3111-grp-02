package lk.quizlink.multicast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Utility for discovering and selecting network interfaces suitable for LAN multicast.
 */
public final class MulticastInterfaces {

    private static final Logger LOGGER = Logger.getLogger(MulticastInterfaces.class.getName());

    private MulticastInterfaces() {
    }

    /**
     * Picks the default network interface for multicast.
     * Selects the first interface that is up, supports multicast, is not loopback,
     * and has at least one IPv4 address. If none matches, falls back to the loopback interface.
     *
     * @return a suitable NetworkInterface, or null if none can be found
     */
    public static NetworkInterface defaultInterface() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface netIf = interfaces.nextElement();
                    if (isUsable(netIf) && !netIf.isLoopback()) {
                        return netIf;
                    }
                }
            }
            return findLoopbackInterface();
        } catch (SocketException e) {
            LOGGER.log(Level.WARNING, "Failed to enumerate network interfaces", e);
            return null;
        }
    }

    /**
     * Lists all usable network interfaces that are up and have at least one IPv4 address.
     * This method allows the host UI to let the user select a specific LAN interface.
     *
     * @return an unmodifiable list of usable network interfaces
     */
    public static List<NetworkInterface> listUsableInterfaces() {
        List<NetworkInterface> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface netIf = interfaces.nextElement();
                    if (isUsable(netIf)) {
                        result.add(netIf);
                    }
                }
            }
        } catch (SocketException e) {
            LOGGER.log(Level.WARNING, "Failed to list usable network interfaces", e);
        }
        return List.copyOf(result);
    }

    /**
     * A network interface paired with a human-readable label for combo boxes, for example
     * {@code "Wi-Fi (192.168.1.23)"}. {@link #toString()} returns the label so a Swing
     * {@code JComboBox} can show it directly.
     *
     * @param networkInterface the interface to join or send on
     * @param label            display name plus first IPv4 address
     */
    public record InterfaceOption(NetworkInterface networkInterface, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    /**
     * Lists {@link #listUsableInterfaces()} as labelled options, with the
     * {@link #defaultInterface()} first so a combo box selects it by default.
     * Enumerating interfaces can take a moment on Windows: call this off the Swing EDT.
     */
    public static List<InterfaceOption> usableInterfaceOptions() {
        NetworkInterface preferred = defaultInterface();
        List<InterfaceOption> options = new ArrayList<>();
        for (NetworkInterface netIf : listUsableInterfaces()) {
            InterfaceOption option = new InterfaceOption(netIf, describe(netIf));
            if (netIf.equals(preferred)) {
                options.add(0, option);
            } else {
                options.add(option);
            }
        }
        return List.copyOf(options);
    }

    /** Label for an interface: its display name and first IPv4 address. */
    public static String describe(NetworkInterface netIf) {
        if (netIf == null) {
            return label(null, null);
        }
        String ipv4 = null;
        Enumeration<InetAddress> addresses = netIf.getInetAddresses();
        while (addresses.hasMoreElements()) {
            InetAddress address = addresses.nextElement();
            if (address instanceof Inet4Address) {
                ipv4 = address.getHostAddress();
                break;
            }
        }
        String name = netIf.getDisplayName() != null ? netIf.getDisplayName() : netIf.getName();
        return label(name, ipv4);
    }

    /** Pure formatting rule behind {@link #describe(NetworkInterface)}. */
    static String label(String displayName, String ipv4) {
        String name = displayName == null || displayName.isBlank() ? "System default" : displayName.trim();
        return ipv4 == null || ipv4.isBlank() ? name : name + " (" + ipv4 + ")";
    }

    private static boolean isUsable(NetworkInterface netIf) {
        try {
            return netIf.isUp() && hasIpv4Address(netIf) && (netIf.supportsMulticast() || netIf.isLoopback());
        } catch (SocketException e) {
            return false;
        }
    }

    private static boolean hasIpv4Address(NetworkInterface netIf) {
        Enumeration<InetAddress> addresses = netIf.getInetAddresses();
        while (addresses.hasMoreElements()) {
            if (addresses.nextElement() instanceof Inet4Address) {
                return true;
            }
        }
        return false;
    }

    private static NetworkInterface findLoopbackInterface() {
        try {
            NetworkInterface loopback = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress());
            if (loopback != null && loopback.isUp()) {
                return loopback;
            }
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface netIf = interfaces.nextElement();
                    if (netIf.isUp() && netIf.isLoopback()) {
                        return netIf;
                    }
                }
            }
        } catch (SocketException e) {
            LOGGER.log(Level.FINE, "Failed to locate loopback interface", e);
        }
        return null;
    }
}
