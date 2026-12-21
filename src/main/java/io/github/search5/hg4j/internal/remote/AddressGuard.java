/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.ConnectionTarget;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Checks a remote address before connecting, to keep the library from being used to reach internal services.
 *
 * <p>The decision is made on the resolved address bytes, not on the host text, and the checked address is returned so that the
 * caller connects to exactly that address. A host that looks numeric is rejected without resolving unless it is four decimal
 * parts without leading zeros.
 *
 * @implNote Resolved addresses are normalized to 16 bytes (IPv4 as an IPv4-mapped address). The default deny table covers
 *     loopback and the unspecified IPv4 range ({@code 127/8}, {@code 0/8}), link-local and cloud metadata ({@code 169.254/16}
 *     and {@code 100.100.100.200}), IPv6 {@code ::}, {@code ::1}, {@code fe80::/10}, {@code fd00:ec2::254},
 *     {@code fd20:ce::254}, and IPv6 forms that embed a denied IPv4 address (IPv4-mapped, IPv4-compatible, {@code 64:ff9b::/96},
 *     the {@code 64:ff9b:1::/48} local-use NAT64 laid out as in RFC 6052, {@code 2002::/16} 6to4, and the IPv4-translated
 *     {@code ::ffff:0:0:0/96}). The policy's allowed ranges override the default table; extra denied ranges and the
 *     application's checker are applied afterwards, and the checker sees every resolved address. All resolved addresses of a
 *     name are checked, and the first one is returned for connecting. An IPv6 literal is parsed without DNS; a zone id is
 *     stripped for the check.
 */
public final class AddressGuard {
    /** Text whose every part is decimal or {@code 0x} hexadecimal: the forms a legacy address parser reads as a numeric address. */
    private static final Pattern NUMERIC_FORM = Pattern.compile("(0[xX][0-9a-fA-F]*|[0-9]+)(\\.(0[xX][0-9a-fA-F]*|[0-9]+))*\\.?");
    private static final Pattern DOTTED_QUAD = Pattern.compile("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}");

    /** One range ({@code address/length}); the address is normalized to 16 bytes (IPv4 as mapped, with the length shifted by 96). */
    private record Range(byte[] base, int bits) {
        boolean contains(byte[] addr16) {
            int full = bits / 8;
            for (int i = 0; i < full; i++) {
                if (base[i] != addr16[i]) {
                    return false;
                }
            }
            int rem = bits % 8;
            if (rem == 0) {
                return true;
            }
            int mask = (0xff << (8 - rem)) & 0xff;
            return (base[full] & mask) == (addr16[full] & mask);
        }
    }

    private final AddressPolicy policy;
    private final List<Range> allowed = new ArrayList<>();
    private final List<Range> extraDenied = new ArrayList<>();

    /**
     * Creates a guard for a policy.
     *
     * @param policy allowed ranges, extra denied ranges, and an optional checker
     * @throws IllegalArgumentException if a configured range is malformed
     */
    public AddressGuard(AddressPolicy policy) {
        this.policy = policy;
        for (String a : policy.allowedRanges()) {
            allowed.add(range(a));
        }
        for (String a : policy.extraDeniedRanges()) {
            extraDenied.add(range(a));
        }
    }

    static final String UNRESOLVED = "the host cannot be resolved";

    /**
     * Checks a connection that goes through a proxy.
     *
     * @param scheme URL scheme
     * @param host host name or address literal
     * @param port port number
     * @param path request path
     * @return the checked target, or {@code null} if the name cannot be resolved locally and only the proxy can resolve it
     *     (the connection cannot use a checked IP, so it is left to the proxy)
     * @throws RemoteException with kind {@code ADDRESS_REJECTED} if an address literal or a locally resolved address is
     *     denied; also if the name cannot be resolved and the policy has an application checker, because that checker must
     *     see the real IP
     */
    public @org.jspecify.annotations.Nullable ConnectionTarget checkViaProxy(String scheme, String host, int port, String path)
            throws RemoteException {
        try {
            return check(scheme, host, port, path);
        } catch (RemoteException e) {
            if (e.kind() == HgErrorKind.ADDRESS_REJECTED && UNRESOLVED.equals(e.getMessage()) && policy.checker() == null) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Checks that a connection is allowed and returns the address to connect to.
     *
     * @param scheme URL scheme
     * @param host host name or address literal
     * @param port port number; must be 1 to 65535
     * @param path request path
     * @return the target, bound to the first resolved address
     * @throws RemoteException with kind {@code ADDRESS_REJECTED} if the port, the host form, or any resolved address is not
     *     allowed, or the name cannot be resolved
     */
    public ConnectionTarget check(String scheme, String host, int port, String path) throws RemoteException {
        if (port < 1 || port > 65535) {
            throw rejected("the port is not allowed");
        }
        List<InetAddress> addrs = resolve(host);
        for (InetAddress a : addrs) {
            byte[] b = to16(a);
            boolean denyDefault = deniedByDefault(b);
            if (denyDefault && !inAny(allowed, b)) {
                throw rejected("the address is not allowed");
            }
            if (inAny(extraDenied, b)) {
                throw rejected("the address is not allowed");
            }
        }
        ConnectionTarget target = new ConnectionTarget(scheme, host, port, path, addrs.get(0));
        if (policy.checker() != null) {
            for (InetAddress a : addrs) {
                if (!policy.checker().permit(new ConnectionTarget(scheme, host, port, path, a))) {
                    throw rejected("the address is not allowed by the application");
                }
            }
        }
        return target;
    }

    private static RemoteException rejected(String message) {
        return new RemoteException(HgErrorKind.ADDRESS_REJECTED, message);
    }

    private static boolean inAny(List<Range> ranges, byte[] addr16) {
        for (Range r : ranges) {
            if (r.contains(addr16)) {
                return true;
            }
        }
        return false;
    }

    private static List<InetAddress> resolve(String host) throws RemoteException {
        if (host.isEmpty() || host.indexOf('%') >= 0 && host.indexOf(':') < 0) {
            throw rejected("the host is not allowed");
        }
        try {
            if (host.indexOf(':') >= 0) { // IPv6 literal (no DNS lookup)
                String h = host;
                int zone = h.indexOf('%');
                if (zone >= 0) {
                    h = h.substring(0, zone);
                }
                if (!h.matches("[0-9a-fA-F:.]+")) {
                    throw rejected("the host is not allowed");
                }
                return List.of(InetAddress.getByName("[" + h + "]"));
            }
            if (NUMERIC_FORM.matcher(host).matches()) {
                if (!DOTTED_QUAD.matcher(host).matches()) {
                    throw rejected("the host is not allowed");
                }
                String[] p = host.split("\\.");
                byte[] b = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int v = Integer.parseInt(p[i]);
                    if (v > 255) {
                        throw rejected("the host is not allowed");
                    }
                    b[i] = (byte) v;
                }
                return List.of(InetAddress.getByAddress(b));
            }
            String name = host.toLowerCase(Locale.ROOT);
            String bare = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
            if (bare.isEmpty()) {
                throw rejected("the host is not allowed");
            }
            boolean loopbackName = bare.equals("localhost") || bare.endsWith(".localhost");
            InetAddress[] all;
            try {
                all = InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                // a loopback name is never left to the proxy even if it does not resolve; if it resolves it is judged by address bytes
                throw rejected(loopbackName ? "the host is not allowed" : UNRESOLVED);
            }
            if (all.length == 0) {
                throw rejected(UNRESOLVED);
            }
            return List.of(all);
        } catch (UnknownHostException e) {
            throw rejected(UNRESOLVED);
        }
    }

    private static byte[] to16(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 16) {
            return b;
        }
        byte[] out = new byte[16];
        out[10] = (byte) 0xff;
        out[11] = (byte) 0xff;
        System.arraycopy(b, 0, out, 12, 4);
        return out;
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
    }

    private static boolean deniedV4(int a, int b, int c, int d) {
        if (a == 127 || a == 0) { // loopback and the unspecified ("this network") range
            return true;
        }
        if (a == 169 && b == 254) { // link-local, cloud metadata
            return true;
        }
        return a == 100 && b == 100 && c == 100 && d == 200;
    }

    /** Default deny table. An embedded IPv4 address is judged by the IPv4 rules. */
    private static boolean deniedByDefault(byte[] b) {
        if (isV4Mapped(b)) {
            return deniedV4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff);
        }
        boolean zeroPrefix96 = true;
        for (int i = 0; i < 12; i++) {
            zeroPrefix96 &= b[i] == 0;
        }
        if (zeroPrefix96) { // ::, ::1, ::a.b.c.d (IPv4-compatible)
            return deniedV4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff) || isZero(b, 12, 15);
        }
        if ((b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0x80) { // fe80::/10
            return true;
        }
        if (matches(b, new int[] {0xfd, 0x00, 0x0e, 0xc2}, 4, 15, 0x02, 0x54) || matches(b, new int[] {0xfd, 0x20, 0x00, 0xce}, 4, 15, 0x02, 0x54)) {
            return true; // fd00:ec2::254, fd20:ce::254
        }
        if ((b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) {
            boolean z4 = b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0 && b[8] == 0 && b[9] == 0 && b[10] == 0 && b[11] == 0;
            if (z4) { // 64:ff9b::/96 NAT64
                return deniedV4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff);
            }
            if (b[4] == 0 && b[5] == 1) { // 64:ff9b:1::/48 local-use NAT64: RFC 6052 /48 layout (IPv4 in the 7th, 8th, 10th, and 11th bytes)
                return deniedV4(b[6] & 0xff, b[7] & 0xff, b[9] & 0xff, b[10] & 0xff);
            }
        }
        if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) { // 2002::/16 6to4
            return deniedV4(b[2] & 0xff, b[3] & 0xff, b[4] & 0xff, b[5] & 0xff);
        }
        // ::ffff:0:a.b.c.d (IPv4 translated, ::ffff:0:0:0/96)
        boolean translated = true;
        for (int i = 0; i < 8; i++) {
            translated &= b[i] == 0;
        }
        if (translated && (b[8] & 0xff) == 0xff && (b[9] & 0xff) == 0xff && b[10] == 0 && b[11] == 0) {
            return deniedV4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff);
        }
        return false;
    }

    private static boolean isZero(byte[] b, int from, int to) {
        for (int i = from; i <= to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** Whether the first bytes equal {@code head}, the middle is zero, and the last two bytes are {@code a} and {@code z} (the {@code fd00:ec2::254} shape). */
    private static boolean matches(byte[] b, int[] head, int zeroFrom, int last, int a, int z) {
        for (int i = 0; i < head.length; i++) {
            if ((b[i] & 0xff) != head[i]) {
                return false;
            }
        }
        for (int i = zeroFrom; i < last - 1; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[last - 1] & 0xff) == a && (b[last] & 0xff) == z;
    }

    private static final java.util.regex.Pattern V4 =
            java.util.regex.Pattern.compile("(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");

    /**
     * Checks the text of an allowed or denied range without resolving any name.
     *
     * @param text an address literal or a CIDR text
     * @throws IllegalArgumentException if the text is not a numeric IPv4 or IPv6 address with an optional prefix length
     */
    public static void checkRangeText(String text) {
        range(text);
    }

    private static final java.util.regex.Pattern PREFIX = java.util.regex.Pattern.compile("0|[1-9][0-9]{0,2}");

    private static Range range(String text) {
        String t = text.strip();
        int slash = t.indexOf('/');
        String addr = slash < 0 ? t : t.substring(0, slash);
        // the form of the text decides the family: an IPv6 text keeps its IPv6 prefix length even when it holds an IPv4 address (::ffff:0:0/96)
        boolean v6 = addr.indexOf(':') >= 0;
        if (v6 ? addr.indexOf('%') >= 0 : !V4.matcher(addr).matches()) {
            throw new IllegalArgumentException("bad address range (not a numeric address): " + text);
        }
        String len = slash < 0 ? null : t.substring(slash + 1);
        if (len != null && !PREFIX.matcher(len).matches()) {
            throw new IllegalArgumentException("bad range length: " + text);
        }
        try {
            // Both forms are numeric literals here, so no name lookup can happen.
            InetAddress a = InetAddress.getByName(v6 ? "[" + addr + "]" : addr);
            int max = v6 ? 128 : 32;
            int bits = len == null ? max : Integer.parseInt(len);
            if (bits > max) {
                throw new IllegalArgumentException("bad range length: " + text);
            }
            return new Range(to16(a), v6 ? bits : bits + 96);
        } catch (UnknownHostException | NumberFormatException e) {
            throw new IllegalArgumentException("bad address range: " + text, e);
        }
    }
}
