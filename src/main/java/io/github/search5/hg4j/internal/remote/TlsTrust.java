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

import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import org.jspecify.annotations.Nullable;

/**
 * Validates HTTPS server certificates, choosing the rule per host from the configuration: {@code web.cacerts} and, in
 * {@code [hostsecurity]}, {@code <host>:fingerprints}, {@code <host>:verifycertsfile}, and {@code minimumprotocol} (global and
 * {@code <host>:}).
 *
 * <ul>
 *   <li>The default is the JDK system trust store with host name verification and a minimum protocol of TLS 1.2. No setting
 *       turns validation off.
 *   <li>With {@code web.cacerts} only the certificates in that file are trusted; there is no fallback to the system store. A
 *       host's {@code verifycertsfile} takes precedence over it.
 *   <li>With {@code fingerprints} for a host, the SHA-256 or SHA-512 hash of the DER-encoded server certificate must be in the
 *       list instead of a chain validation, and this overrides all other settings. Host name and validity period are still
 *       checked (unlike Mercurial, the name check is not turned off). {@code sha1} entries are ignored; a list with only
 *       {@code sha1} entries is a configuration error rather than a fallback to chain validation.
 *   <li>Configuration errors (unreadable file, unknown value) are reported with kind {@code CONFIG} on the first connection to
 *       that host. Messages never contain file paths.
 * </ul>
 *
 * @implNote Only engine-based connections are supported; the socket-based and anonymous check methods always fail, and
 *     the client-side checks are rejected because this is a client trust manager. A connection without endpoint identification
 *     (host name verification) is refused. Rules and trust managers are cached per host and per file in concurrent maps. A
 *     pinned leaf certificate becomes the only trust anchor of a throwaway key store, and its validity period is checked
 *     separately because chain validation does not check a leaf that is its own anchor.
 */
final class TlsTrust extends X509ExtendedTrustManager {
    /** Reason for a rejection. The text is a fixed English sentence without paths, passwords, or certificate contents. */
    enum Reason {
        UNTRUSTED("the server certificate is not trusted"),
        NAME("the server certificate does not match the host name"),
        EXPIRED("the server certificate has expired or is not yet valid"),
        PIN("the server certificate does not match the configured fingerprint"),
        PROTOCOL("the server does not offer an acceptable TLS version"),
        CONFIG("the TLS settings are not valid"),
        OTHER("the server certificate was not accepted");

        final String text;

        Reason(String text) {
            this.text = text;
        }
    }

    /** A validation rejection. It travels in the cause chain of the TLS handshake failure, from which {@link HttpPeer} reads it. */
    static final class VerifyException extends CertificateException {
        private static final long serialVersionUID = 1L;
        final transient Reason reason;

        VerifyException(Reason reason, String text) {
            super(text);
            this.reason = reason;
        }
    }

    private static final String[] NAMES = {"TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"};

    /** Rule for one host: minimum protocol rank, pinned hashes (32 bytes for SHA-256, 64 for SHA-512), and the CA file if any. */
    private record Rule(int minimum, List<byte[]> pins, @Nullable Path verifyFile) {}

    private final EffectiveConfig config;
    private final Map<String, Rule> rules = new ConcurrentHashMap<>();
    private final Map<String, X509ExtendedTrustManager> managers = new ConcurrentHashMap<>();
    private volatile @Nullable X509ExtendedTrustManager system;

    TlsTrust(EffectiveConfig config) {
        this.config = config;
    }

    /** Returns a TLS context that validates with these rules. */
    SSLContext context() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {this}, null);
            return ctx;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TLS is not available", e);
        }
    }

    /** Returns the protocols the client offers: TLS 1.3 and 1.2, and TLS 1.1 and 1.0 only if some setting allows a lower minimum. */
    String[] enabledProtocols() {
        boolean low = false;
        for (String key : config.toConfigSet().names("hostsecurity")) {
            if (key.equals("minimumprotocol") || key.endsWith(":minimumprotocol")) {
                String v = config.get("hostsecurity", key);
                if (v != null && (v.strip().equalsIgnoreCase("tls1.0") || v.strip().equalsIgnoreCase("tls1.1"))) {
                    low = true;
                }
            }
        }
        return low ? new String[] {"TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1"} : new String[] {"TLSv1.3", "TLSv1.2"};
    }

    // ---- reading rules ----

    private static VerifyException configError(String text) {
        return new VerifyException(Reason.CONFIG, text);
    }

    private static int rank(String protocol) {
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(protocol)) {
                return i;
            }
        }
        return -1;
    }

    private int parseMinimum(@Nullable String value) throws VerifyException {
        if (value == null) {
            return -1;
        }
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "tls1.0" -> 0;
            case "tls1.1" -> 1;
            case "tls1.2" -> 2;
            case "tls1.3" -> 3;
            default -> throw configError("the minimum TLS version setting is not valid");
        };
    }

    private Rule rule(String host) throws VerifyException {
        Rule r = rules.get(host);
        if (r == null) {
            r = readRule(host);
            rules.put(host, r);
        }
        return r;
    }

    private Rule readRule(String host) throws VerifyException {
        int min = parseMinimum(config.get("hostsecurity", host + ":minimumprotocol"));
        if (min < 0) {
            min = parseMinimum(config.get("hostsecurity", "minimumprotocol"));
        }
        if (min < 0) {
            min = 2;
        }
        String fp = config.get("hostsecurity", host + ":fingerprints");
        List<byte[]> pins = new ArrayList<>();
        if (fp != null) {
            for (String item : fp.split("[,\\s]+")) {
                if (item.isEmpty()) {
                    continue;
                }
                int colon = item.indexOf(':');
                if (colon < 0) {
                    throw configError("the fingerprint setting is not valid");
                }
                String alg = item.substring(0, colon).toLowerCase(Locale.ROOT);
                String hex = item.substring(colon + 1).replace(":", "");
                if (alg.equals("sha256") || alg.equals("sha512")) {
                    try {
                        byte[] b = HexFormat.of().parseHex(hex.toLowerCase(Locale.ROOT));
                        if (b.length != (alg.equals("sha256") ? 32 : 64)) {
                            throw configError("the fingerprint setting is not valid");
                        }
                        pins.add(b);
                    } catch (IllegalArgumentException e) {
                        throw configError("the fingerprint setting is not valid");
                    }
                } else if (!alg.equals("sha1")) {
                    throw configError("the fingerprint setting is not valid");
                }
            }
            if (pins.isEmpty()) {
                // a list with only sha1 entries is unusable; reject instead of falling back to chain validation
                throw configError("the fingerprint setting has no supported hash (use sha256 or sha512)");
            }
        }
        Path verify = null;
        String vf = config.get("hostsecurity", host + ":verifycertsfile");
        if (vf == null) {
            vf = config.get("web", "cacerts");
        }
        if (vf != null) {
            verify = Path.of(vf.strip());
        }
        // the hash algorithm is told by length (32 bytes for sha256, 64 for sha512)
        return new Rule(min, pins, verify);
    }

    // ---- trust managers ----

    private X509ExtendedTrustManager systemManager() throws VerifyException {
        X509ExtendedTrustManager s = system;
        if (s == null) {
            s = extended(null);
            system = s;
        }
        return s;
    }

    private static X509ExtendedTrustManager extended(@Nullable KeyStore ks) throws VerifyException {
        try {
            TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            f.init(ks);
            for (TrustManager t : f.getTrustManagers()) {
                if (t instanceof X509ExtendedTrustManager x) {
                    return x;
                }
            }
        } catch (GeneralSecurityException e) {
            throw new VerifyException(Reason.OTHER, "TLS trust is not available");
        }
        throw new VerifyException(Reason.OTHER, "TLS trust is not available");
    }

    private X509ExtendedTrustManager fileManager(Path file) throws VerifyException {
        X509ExtendedTrustManager m = managers.get(file.toString());
        if (m != null) {
            return m;
        }
        Collection<? extends Certificate> certs;
        try (InputStream in = Files.newInputStream(file)) {
            certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            throw configError("the CA certificates file cannot be read");
        }
        if (certs.isEmpty()) {
            throw configError("the CA certificates file has no certificates");
        }
        try {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int i = 0;
            for (Certificate c : certs) {
                ks.setCertificateEntry("ca" + i++, c);
            }
            m = extended(ks);
        } catch (IOException | GeneralSecurityException e) {
            throw configError("the CA certificates file cannot be read");
        }
        managers.put(file.toString(), m);
        return m;
    }

    private static X509ExtendedTrustManager anchoredOn(X509Certificate leaf) throws VerifyException {
        try {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("pinned", leaf);
            return extended(ks);
        } catch (IOException | GeneralSecurityException e) {
            throw new VerifyException(Reason.OTHER, "TLS trust is not available");
        }
    }

    private static boolean pinned(X509Certificate leaf, List<byte[]> pins) throws VerifyException {
        try {
            byte[] der = leaf.getEncoded();
            byte[] s256 = MessageDigest.getInstance("SHA-256").digest(der);
            byte[] s512 = MessageDigest.getInstance("SHA-512").digest(der);
            for (byte[] p : pins) {
                if (MessageDigest.isEqual(p, p.length == 32 ? s256 : s512)) {
                    return true;
                }
            }
            return false;
        } catch (GeneralSecurityException e) {
            throw new VerifyException(Reason.OTHER, "TLS trust is not available");
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        String peer = engine == null ? null : engine.getPeerHost();
        if (peer == null || peer.isEmpty() || chain == null || chain.length == 0) {
            throw new VerifyException(Reason.OTHER, Reason.OTHER.text);
        }
        String host = peer.toLowerCase(Locale.ROOT);
        if (engine.getSSLParameters().getEndpointIdentificationAlgorithm() == null
                || engine.getSSLParameters().getEndpointIdentificationAlgorithm().isEmpty()) {
            // refuse a connection on which host name verification is off
            throw new VerifyException(Reason.NAME, Reason.NAME.text);
        }
        Rule r = rule(host);
        SSLSession hs = engine.getHandshakeSession();
        if (hs == null || rank(hs.getProtocol()) < r.minimum()) {
            throw new VerifyException(Reason.PROTOCOL, Reason.PROTOCOL.text);
        }
        X509ExtendedTrustManager tm;
        if (!r.pins().isEmpty()) {
            if (!pinned(chain[0], r.pins())) {
                throw new VerifyException(Reason.PIN, Reason.PIN.text);
            }
            try {
                chain[0].checkValidity(); // a leaf that is its own trust anchor is not date-checked by chain validation
            } catch (CertificateException e) {
                throw classify(e);
            }
            tm = anchoredOn(chain[0]);
        } else if (r.verifyFile() != null) {
            tm = fileManager(r.verifyFile());
        } else {
            tm = systemManager();
        }
        try {
            tm.checkServerTrusted(chain, authType, engine);
        } catch (CertificateException e) {
            throw classify(e);
        }
    }

    /** Maps a JDK validation failure to a {@link Reason}. */
    private static VerifyException classify(CertificateException e) {
        Reason reason = null;
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof CertificateExpiredException || t instanceof CertificateNotYetValidException) {
                reason = Reason.EXPIRED;
                break;
            }
            if (t instanceof CertPathValidatorException v && (v.getReason() == CertPathValidatorException.BasicReason.EXPIRED
                    || v.getReason() == CertPathValidatorException.BasicReason.NOT_YET_VALID)) {
                reason = Reason.EXPIRED;
                break;
            }
        }
        if (reason == null) {
            boolean path = false;
            for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
                path |= t instanceof CertPathBuilderException || t instanceof CertPathValidatorException
                        || t.getClass().getSimpleName().equals("ValidatorException");
            }
            String m = String.valueOf(e.getMessage());
            if (path) {
                reason = Reason.UNTRUSTED;
            } else if (m.contains("No subject alternative") || m.contains("No name matching") || m.contains("subject alternative names")
                    || m.contains("hostname")) {
                reason = Reason.NAME;
            } else {
                reason = Reason.OTHER;
            }
        }
        return new VerifyException(reason, reason.text);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        throw new VerifyException(Reason.OTHER, "only engine based connections are supported");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new VerifyException(Reason.OTHER, "only engine based connections are supported");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        throw new CertificateException("this is a client side trust manager");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        throw new CertificateException("this is a client side trust manager");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("this is a client side trust manager");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
