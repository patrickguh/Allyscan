package ca.allyscan.audit;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Stops the scanner from being pointed at addresses only this server can reach.
 *
 * Allyscan fetches whatever URL a stranger types in, from inside our own network.
 * Without this check, "http://localhost:8080" or Fly's private fdaa:: network
 * would be fetched by our server and the result shown back to them - the
 * classic SSRF (server-side request forgery) hole.
 *
 * Checks the resolved IP addresses, not the hostname text: "localtest.me" or a
 * DNS record the attacker controls can point at 127.0.0.1 just as easily as the
 * literal "127.0.0.1" can.
 */
public final class UrlGuard {

    private UrlGuard() { }

    /** A URL we refuse to fetch. The message is safe to show the person who submitted it. */
    public static class BlockedUrlException extends IllegalArgumentException {
        BlockedUrlException(String message) {
            super(message);
        }
    }

    /** Throws {@link BlockedUrlException} unless url is http(s) on a host that resolves only to public addresses. */
    public static void requirePublicHttpUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url == null ? "" : url.strip());
        } catch (IllegalArgumentException e) {
            throw new BlockedUrlException("That isn't a valid URL (it needs to start with http:// or https://).");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BlockedUrlException("That isn't a valid URL (it needs to start with http:// or https://).");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new BlockedUrlException("That URL doesn't include a website address.");
        }
        requirePublicHost(uri.getHost());
    }

    /** Throws {@link BlockedUrlException} unless every address the host resolves to is public. */
    public static void requirePublicHost(String host) {
        InetAddress[] addresses;
        try {
            // URI keeps the brackets on IPv6 literals ("[::1]"); the resolver wants them off.
            addresses = InetAddress.getAllByName(host.replaceAll("^\\[|]$", ""));
        } catch (UnknownHostException e) {
            throw new BlockedUrlException("Couldn't find the website " + host + " — check the address for typos.");
        }
        // All of them, not just the first: a host with one public and one private
        // record could be connected to via either.
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new BlockedUrlException("Allyscan only scans public websites, and " + host
                        + " points to a private or internal network address.");
            }
        }
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress()       // 0.0.0.0, ::
                || address.isLoopbackAddress()    // 127.0.0.0/8, ::1
                || address.isLinkLocalAddress()   // 169.254.0.0/16 (cloud metadata), fe80::/10
                || address.isSiteLocalAddress()   // 10/8, 172.16/12, 192.168/16, fec0::/10
                || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            return !(first == 0                                   // 0.0.0.0/8 "this network"
                    || (first == 100 && second >= 64 && second <= 127) // 100.64/10 carrier-grade NAT
                    || (first == 192 && second == 0 && (b[2] & 0xff) == 0) // 192.0.0.0/24 IETF reserved
                    || (first == 198 && (second == 18 || second == 19))   // 198.18/15 benchmarking
                    || first >= 240);                             // 240/4 reserved, incl. broadcast
        }
        if (address instanceof Inet6Address) {
            // fc00::/7 unique-local. Java's isSiteLocalAddress() only knows the
            // deprecated fec0::/10, and Fly's private network lives at fdaa::/16.
            if ((b[0] & 0xfe) == 0xfc) {
                return false;
            }
            // ::ffff:a.b.c.d written as IPv6 - judge the IPv4 address inside it.
            if (isPrefixZeros(b, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                return isPublicEmbeddedIpv4(b);
            }
            // 64:ff9b::/96 NAT64 also wraps an IPv4 address.
            if ((b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff
                    && (b[3] & 0xff) == 0x9b && isZeros(b, 4, 12)) {
                return isPublicEmbeddedIpv4(b);
            }
        }
        return true;
    }

    private static boolean isPublicEmbeddedIpv4(byte[] b) {
        try {
            return isPublic(InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]}));
        } catch (UnknownHostException impossible) {
            return false; // only thrown for a wrong-length array
        }
    }

    private static boolean isPrefixZeros(byte[] b, int length) {
        return isZeros(b, 0, length);
    }

    private static boolean isZeros(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
