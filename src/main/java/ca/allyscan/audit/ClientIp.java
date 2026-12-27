package ca.allyscan.audit;

import jakarta.servlet.http.HttpServletRequest;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/** Works out which visitor a request came from, for per-person limits. */
final class ClientIp {

    private ClientIp() { }

    /**
     * On Fly, every request arrives through Fly's proxy, so getRemoteAddr() is the
     * proxy's address and would put every visitor in the same bucket. Fly's proxy
     * puts the real visitor's address in Fly-Client-IP, replacing any value the
     * visitor sent themselves.
     *
     * Deliberately not X-Forwarded-For: the visitor controls the start of that
     * header, so anyone could claim a new address on every request.
     *
     * IPv6 addresses are cut down to their /64 network. A home connection is
     * usually handed a whole /64 - billions of addresses - so counting single
     * IPv6 addresses would let one person rotate through fresh ones forever.
     */
    static String of(HttpServletRequest request) {
        String flyClientIp = request.getHeader("Fly-Client-IP");
        String raw = (flyClientIp != null && !flyClientIp.isBlank()) ? flyClientIp.strip() : request.getRemoteAddr();
        return normalize(raw);
    }

    static String normalize(String raw) {
        // getByName() would do a DNS lookup on anything that isn't an IP literal; never let it.
        if (raw == null || !raw.matches("[0-9a-fA-F:.]+")) {
            return String.valueOf(raw);
        }
        try {
            InetAddress address = InetAddress.getByName(raw);
            if (address instanceof Inet6Address) {
                byte[] b = address.getAddress();
                return String.format("%02x%02x:%02x%02x:%02x%02x:%02x%02x::/64",
                        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]);
            }
            return address.getHostAddress();
        } catch (UnknownHostException e) {
            return raw; // malformed - still a usable bucket key
        }
    }
}
