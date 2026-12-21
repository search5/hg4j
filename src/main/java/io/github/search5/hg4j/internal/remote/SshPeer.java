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
import io.github.search5.hg4j.transport.ConnectionTarget;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier;
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.common.session.SessionContext;
import org.jspecify.annotations.Nullable;

/**
 * Wire connection to an SSH source.
 *
 * <p>Opens an exec channel running {@code <remotecmd> -R <path> serve --stdio} with an Apache MINA SSHD client; no external
 * {@code ssh} program is run. Only public-key authentication is used (a password is never sent over SSH and never prompted
 * for), and keys and settings in {@code ~/.ssh} are not read. The server key is verified only in the way the application gave
 * (pinned fingerprints, or a {@code known_hosts} file); without a choice {@code ~/.ssh/known_hosts} is used, and if a host is
 * not listed there it is rejected. Must be closed.
 *
 * @implNote The remote's standard error is drained on a daemon thread; only the last 64 KiB is kept, and the tail shown in
 *     diagnostics is limited to 300 bytes. Banner noise before the {@code hello} answer is skipped (a line of digits only,
 *     shorter than ten characters, is the length of the answer; the noise is capped at 1 MiB). The handshake sends
 *     {@code hello} and {@code between} together and, if {@code protocaps} is advertised, announces the accepted compression
 *     list. The {@code capabilities:} line is the last one whose name is exactly that; an empty list means the peer is not a
 *     Mercurial server (as in Mercurial 7.2). Streamed answers share the one connection, so the returned stream's
 *     {@code close()} does nothing; the end is given by the format. The pinned-fingerprint comparison ignores a
 *     {@code SHA256:} prefix and trailing {@code =}. One request at a time; not thread-safe.
 */
final class SshPeer implements Peer {
    private static final int NOISE_MAX = 1 << 20;
    private static final int STDERR_KEEP = 64 * 1024;
    private static final long FINISH_WAIT_MILLIS = 5_000;
    private static final long ERR_SETTLE_MILLIS = 500;
    private static final String ZERO = "0000000000000000000000000000000000000000";

    /** Declared argument names per command; {@code *} stands for the remaining named arguments. */
    private static final Map<String, List<String>> DECL = Map.ofEntries(Map.entry("hello", List.of()),
            Map.entry("between", List.of("pairs")), Map.entry("batch", List.of("*", "cmds")), Map.entry("getbundle", List.of("*")),
            Map.entry("heads", List.of()), Map.entry("lheads", List.of()), Map.entry("known", List.of("nodes", "*")), Map.entry("lookup", List.of("key")),
            Map.entry("listkeys", List.of("namespace")), Map.entry("branchmap", List.of()),
            Map.entry("changegroup", List.of("roots")), Map.entry("changegroupsubset", List.of("bases", "heads")),
            Map.entry("branches", List.of("nodes")), Map.entry("stream_out", List.of()), Map.entry("protocaps", List.of("caps")),
            Map.entry("clonebundles", List.of()), Map.entry("clonebundles_manifest", List.of("*")),
            Map.entry("get_cached_bundle_inline", List.of("path")), Map.entry("getlfile", List.of("sha")),
            Map.entry("statlfile", List.of("sha")));

    private final RemoteUrl url;
    private final Watchdog watchdog;
    private final Counter received;
    private final long responseMax;
    private SshClient client;
    private ClientSession session;
    private ChannelExec channel;
    private OutputStream toRemote;
    private InputStream fromRemote;
    private final ByteArrayOutputStream errTail = new ByteArrayOutputStream();
    private Map<String, String> caps = Map.of();
    private final RemoteLines lines = new RemoteLines();
    private final Consumer<String> output;
    private Thread errReader;

    SshPeer(RemoteUrl url, Watchdog watchdog, Counter received, long responseMax, Consumer<String> output) {
        this.output = output;
        this.url = url;
        this.watchdog = watchdog;
        this.received = received;
        this.responseMax = responseMax;
    }

    /**
     * Connects, authenticates, starts the remote command, and completes the handshake.
     *
     * @param target the checked address to connect to
     * @param cred SSH key credentials; must not be {@code null} and must be key credentials
     * @param remoteCommand the command line to execute on the remote
     * @param connectTimeout limit for connecting, authenticating, and opening the channel
     * @throws IOException with kind {@code TRANSPORT} if no key was given, authentication fails, or the connection fails;
     *     {@code REMOTE_NOT_FOUND} if the remote is not a Mercurial server; {@code LIMIT_EXCEEDED} for oversized noise or
     *     answers; or {@code CANCELLED} and {@code TIMEOUT} from the watchdog. The connection is closed on failure.
     */
    void open(ConnectionTarget target, @Nullable RemoteCredentials cred, String remoteCommand, Duration connectTimeout)
            throws IOException {
        if (cred == null || !cred.isSshKey()) {
            throw new RemoteException(HgErrorKind.TRANSPORT, "no SSH key was given for the ssh source");
        }
        String user = url.user() != null ? url.user() : cred.user();
        client = SshClient.setUpDefaultClient();
        client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        client.setUserAuthFactories(List.of(UserAuthPublicKeyFactory.INSTANCE)); // no password or interactive authentication
        client.setServerKeyVerifier(verifier(cred.hostVerification()));
        client.setKeyIdentityProvider(org.apache.sshd.common.keyprovider.KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.start();
        try {
            watchdog.check();
            session = client.connect(user, new InetSocketAddress(target.address(), url.port())).verify(connectTimeout)
                    .getSession();
            watchdog.register(() -> {
                if (session != null) {
                    session.close(true);
                }
            });
            FileKeyPairProvider keys = new FileKeyPairProvider(cred.keyFile());
            if (cred.hasPassphrase()) {
                // the char[] copy is wiped after the key is loaded; the String handed to the key reader is immutable
                keys.setPasswordFinder((SessionContext sc, org.apache.sshd.common.NamedResource r, int retry) -> cred.usePassphrase(p -> new String(p)));
            }
            for (KeyPair kp : keys.loadKeys(null)) {
                session.addPublicKeyIdentity(kp);
            }
            if (!session.auth().verify(connectTimeout).isSuccess()) {
                throw new RemoteException(HgErrorKind.TRANSPORT, "SSH authentication failed");
            }
            channel = session.createExecChannel(remoteCommand);
            channel.setStreaming(ClientChannel.Streaming.Sync);
            channel.open().verify(connectTimeout);
            toRemote = channel.getInvertedIn();
            fromRemote = new java.io.BufferedInputStream(watchdog.guard(channel.getInvertedOut()), 1 << 16);
            InputStream err = channel.getInvertedErr();
            Thread t = new Thread(() -> drainErr(err), "hg4j-ssh-stderr");
            t.setDaemon(true);
            t.start();
            errReader = t;
            watchdog.beginPhase();
            handshake();
            watchdog.endPhase();
        } catch (RemoteException e) {
            close();
            throw e;
        } catch (IOException | RuntimeException e) {
            close();
            watchdog.check();
            throw new RemoteException(HgErrorKind.TRANSPORT, "SSH connection failed: " + e.getClass().getSimpleName(), e);
        }
    }

    private static ServerKeyVerifier verifier(@Nullable SshHostVerification v) {
        if (v instanceof SshHostVerification.PinnedFingerprints p) {
            Set<String> want = new java.util.HashSet<>();
            for (String f : p.sha256Fingerprints()) {
                want.add(normalize(f));
            }
            return (session, address, key) -> verifyPinned(want, key);
        }
        Path file = v instanceof SshHostVerification.KnownHostsFile k ? k.file()
                : Path.of(System.getProperty("user.home", "."), ".ssh", "known_hosts");
        return new KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, file);
    }

    private static boolean verifyPinned(Set<String> want, PublicKey key) {
        return want.contains(normalize(KeyUtils.getFingerPrint(key)));
    }

    private static String normalize(String fp) {
        String s = fp.strip();
        if (s.regionMatches(true, 0, "SHA256:", 0, 7)) {
            s = s.substring(7);
        }
        while (s.endsWith("=")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private void drainErr(InputStream err) {
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = err.read(buf)) >= 0) {
                lines.add(buf, n);
                synchronized (errTail) {
                    errTail.write(buf, 0, n);
                    if (errTail.size() > 2 * STDERR_KEEP) {
                        byte[] all = errTail.toByteArray();
                        errTail.reset();
                        errTail.write(all, all.length - STDERR_KEEP, STDERR_KEEP);
                    }
                }
            }
        } catch (IOException e) {
            // the connection was closed
        } finally {
            lines.finish();
        }
    }

    /** Closes the input of the remote command and waits briefly (at most {@code FINISH_WAIT_MILLIS}) for its standard error to end, then delivers the collected {@code remote: } lines. */
    @Override
    public void finish() {
        if (errReader == null) {
            return;
        }
        try {
            toRemote.close();
        } catch (IOException e) {
            // already closed
        }
        long until = System.nanoTime() + FINISH_WAIT_MILLIS * 1_000_000L;
        try {
            while (errReader.isAlive() && !watchdog.tripped() && System.nanoTime() < until) {
                errReader.join(50);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lines.deliver(output);
    }

    @Override
    public String remoteDiagnostics() {
        synchronized (errTail) {
            byte[] all = errTail.toByteArray();
            int from = Math.max(0, all.length - 300);
            return new String(all, from, all.length - from, StandardCharsets.UTF_8).strip();
        }
    }

    private void handshake() throws IOException {
        String pair = ZERO + "-" + ZERO;
        StringBuilder req = new StringBuilder("hello\nbetween\npairs ").append(pair.length()).append('\n').append(pair);
        try {
            watchdog.write(toRemote, req.toString().getBytes(StandardCharsets.ISO_8859_1));
        } catch (RemoteException e) {
            throw e;
        } catch (IOException e) {
            // the remote ended before reading the whole request (for example a missing remote command); the read below sees the end of input and reports the remote's text
        }
        // skip banner noise lines: a line of digits only is the length of the hello answer (1 MiB limit in total)
        long noise = 0;
        String line;
        while (true) {
            line = readLine(NOISE_MAX);
            if (line == null) {
                throw noResponse();
            }
            if (!line.isEmpty() && line.chars().allMatch(c -> c >= '0' && c <= '9') && line.length() < 10) {
                break;
            }
            noise += line.length() + 1;
            if (noise > NOISE_MAX) {
                throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the remote printed too much before its answer");
            }
        }
        int len = Integer.parseInt(line);
        if (len > responseMax) {
            throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the response is larger than the limit");
        }
        byte[] hello = readFully(len);
        String text = new String(hello, StandardCharsets.ISO_8859_1);
        // the line named exactly capabilities (the blank after the colon is optional); the last one wins if there are several, as in Mercurial 7.2
        String prefix = "capabilities:";
        String list = "";
        for (String l : text.split("\n")) {
            if (l.startsWith(prefix)) {
                list = l.substring(prefix.length()).strip();
            }
        }
        Map<String, String> m = new LinkedHashMap<>();
        for (String w : list.split(" +")) {
            if (w.isEmpty()) {
                continue;
            }
            int eq = w.indexOf('=');
            m.put(eq < 0 ? w : w.substring(0, eq), eq < 0 ? "" : w.substring(eq + 1));
        }
        if (m.isEmpty()) {
            throw noResponse(); // Mercurial 7.2 treats a hello answer with an empty capability list as not being Mercurial
        }
        caps = m;
        // answer of between: a length line and its content (one empty line)
        String bl = readLine(64);
        if (bl == null) {
            throw noResponse();
        }
        try {
            int n = Integer.parseInt(bl.strip());
            if (n < 0 || n > responseMax) {
                throw noResponse();
            }
            readFully(n);
        } catch (NumberFormatException e) {
            throw noResponse();
        }
        if (caps.containsKey("protocaps")) {
            byte[] r = call("protocaps", Map.of("caps", "comp=zstd,zlib,none,bzip2 partial-pull".getBytes(StandardCharsets.ISO_8859_1)), 64);
            if (r.length == 0) {
                throw noResponse();
            }
        }
    }

    private RemoteException noResponse() {
        Thread drain = errReader;
        if (drain != null) {
            try {
                drain.join(ERR_SETTLE_MILLIS); // standard error arrives on a separate channel and can lag behind the end of standard output
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String d = remoteDiagnostics();
        return new RemoteException(HgErrorKind.REMOTE_NOT_FOUND,
                "no suitable response from remote hg" + (d.isEmpty() ? "" : " (remote: " + d.replace('\n', ' ') + ")"));
    }

    /** Reads one line without its newline; {@code null} at end of input. A line longer than {@code max} fails with {@code LIMIT_EXCEEDED}. */
    private @Nullable String readLine(int max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while (true) {
            int c = fromRemote.read();
            if (c < 0) {
                return b.size() == 0 ? null : b.toString(StandardCharsets.ISO_8859_1);
            }
            received.add(1);
            if (c == '\n') {
                return b.toString(StandardCharsets.ISO_8859_1);
            }
            if (b.size() >= max) {
                throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the remote line is too long");
            }
            b.write(c);
        }
    }

    private byte[] readFully(int n) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(n, 1 << 16));
        byte[] buf = new byte[8192];
        int left = n;
        while (left > 0) {
            int r = fromRemote.read(buf, 0, Math.min(buf.length, left));
            if (r < 0) {
                throw noResponse();
            }
            received.add(r);
            out.write(buf, 0, r);
            left -= r;
        }
        return out.toByteArray();
    }

    @Override
    public Map<String, String> capabilities() {
        return caps;
    }

    @Override
    public String describe() {
        return url.display();
    }

    private void send(String cmd, Map<String, byte[]> args) throws IOException {
        List<String> decl = DECL.get(cmd);
        if (decl == null) {
            throw new IllegalArgumentException("unknown command " + cmd);
        }
        watchdog.check();
        lines.deliver(output);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes((cmd + "\n").getBytes(StandardCharsets.ISO_8859_1));
        List<String> named = new ArrayList<>(decl);
        named.remove("*");
        for (String d : decl) {
            if (d.equals("*")) {
                List<Map.Entry<String, byte[]>> extras = new ArrayList<>();
                for (Map.Entry<String, byte[]> e : args.entrySet()) {
                    if (!named.contains(e.getKey())) {
                        extras.add(e);
                    }
                }
                out.writeBytes(("* " + extras.size() + "\n").getBytes(StandardCharsets.ISO_8859_1));
                for (Map.Entry<String, byte[]> e : extras) {
                    putArg(out, e.getKey(), e.getValue());
                }
            } else {
                putArg(out, d, args.getOrDefault(d, new byte[0]));
            }
        }
        try {
            watchdog.write(toRemote, out.toByteArray());
        } catch (IOException e) {
            throw lost(e);
        }
    }

    private static void putArg(ByteArrayOutputStream out, String name, byte[] value) {
        out.writeBytes((name + " " + value.length + "\n").getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(value);
    }

    @Override
    public byte[] call(String cmd, Map<String, byte[]> args, long max) throws IOException {
        send(cmd, args);
        try {
            String line = readLine(32);
            if (line == null) {
                throw noResponse();
            }
            int n;
            try {
                n = Integer.parseInt(line.strip());
            } catch (NumberFormatException e) {
                throw noResponse();
            }
            if (n < 0 || n > max) {
                throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the response is larger than the limit");
            }
            return readFully(n);
        } catch (RemoteException e) {
            throw e;
        } catch (IOException e) {
            throw lost(e);
        }
    }

    /** An I/O failure on an established connection is a transport failure, not a repository one (or the deadline or cancellation if that is what cut it). */
    private IOException lost(IOException e) {
        IOException t = watchdog.translate(e);
        return t instanceof RemoteException ? t : new RemoteException(HgErrorKind.TRANSPORT, "the SSH connection was lost", e);
    }

    @Override
    public InputStream stream(String cmd, Map<String, byte[]> args) throws IOException {
        send(cmd, args);
        return counted(fromRemote);
    }

    @Override
    public InputStream rawStream(String cmd, Map<String, byte[]> args) throws IOException {
        send(cmd, args);
        return counted(fromRemote);
    }

    /** A streamed answer does not close the connection; its end is given by the format (the end marker of bundle2 or changegroup). Closing the returned stream leaves the connection open. */
    private InputStream counted(InputStream in) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                int b = in.read();
                if (b >= 0) {
                    received.add(1);
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = in.read(b, off, len);
                if (n > 0) {
                    received.add(n);
                }
                return n;
            }

            @Override
            public void close() {
                // the connection is closed with the peer
            }
        };
    }

    @Override
    public void close() {
        lines.deliver(output);
        try {
            if (channel != null) {
                channel.close(true);
            }
        } finally {
            try {
                if (session != null) {
                    session.close(true);
                }
            } finally {
                if (client != null) {
                    client.stop();
                }
            }
        }
    }

}
