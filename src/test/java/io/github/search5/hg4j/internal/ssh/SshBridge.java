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
package io.github.search5.hg4j.internal.ssh;

import io.github.search5.hg4j.api.Hg;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Test-only bridge that lets a real hg client, configured through {@code ui.ssh}, talk the SSH protocol to the {@code
 * HgSshServer} in this JVM. Instead of a server process, {@code ui.ssh} is set to a small wrapper script (in an mktemp
 * directory) that connects standard input and output (and optionally standard error) to TCP on a temporary 127.0.0.1
 * port. One TCP connection is one SSH session; with {@code withErrorChannel} a second connection carries the error
 * channel (the stderr of a real ssh). Product code never runs external commands.
 */
public final class SshBridge implements AutoCloseable {
    private static final String RELAY = String.join("\n", "import os, socket, sys, threading",
            "port = int(sys.argv[1])", "sid = str(os.getpid())", "use_err = len(sys.argv) > 2 and sys.argv[2] == 'err'",
            "e = None", "if use_err:", "    e = socket.create_connection(('127.0.0.1', port))",
            "    e.sendall(('E' + sid + '\\n').encode())",
            "s = socket.create_connection(('127.0.0.1', port))", "s.sendall(('S' + sid + '\\n').encode())",
            "def err():", "    while True:", "        d = e.recv(65536)", "        if not d:", "            break",
            "        os.write(2, d)", "te = None", "if use_err:", "    te = threading.Thread(target=err, daemon=True)", "    te.start()",
            "def up():", "    while True:", "        d = os.read(0, 65536)", "        if not d:", "            break",
            "        s.sendall(d)", "    s.shutdown(socket.SHUT_WR)", "threading.Thread(target=up, daemon=True).start()",
            "while True:", "    d = s.recv(65536)", "    if not d:", "        break", "    os.write(1, d)",
            "if te is not None:", "    te.join(10)", "");

    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Path script;
    private final boolean withErrorChannel;
    private final Map<String, CompletableFuture<Socket>> errSockets = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** Exceptions raised while handling connections (checked by the tests). */
    public final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
    /** The bytes received and sent for each session, for diagnosis (up to the first 64 KiB). */
    public final List<String> transcripts = Collections.synchronizedList(new ArrayList<>());

    private final io.github.search5.hg4j.server.HgServerPolicy policy;
    private volatile io.github.search5.hg4j.server.LfsServing lfsServing = io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG;

    private volatile String remoteAddress;
    private volatile long errorPause;

    /**
     * Pauses briefly after each flush of the error channel, so that the client reads the server's write pieces one by
     * one.
     */
    public SshBridge pauseAfterErrorFlush(long millis) {
        this.errorPause = millis;
        return this;
    }

    /**
     * The client address used for {@code HG_URL} of hooks (S03 D-9); applied only by constructors that take a policy.
     */
    public SshBridge remoteAddress(String address) {
        this.remoteAddress = address;
        return this;
    }

    /** Whether the server handles LFS (S09 L-24, L-43); applied only by constructors that take a policy. */
    public SshBridge lfsServing(io.github.search5.hg4j.server.LfsServing serving) {
        this.lfsServing = serving;
        return this;
    }

    public SshBridge(Hg hg, Map<String, Object> opts, Path dir, boolean withErrorChannel) throws IOException {
        this(hg, opts, dir, withErrorChannel, null);
    }

    /**
     * When {@code policy} is given, the server is built from it instead of the policy in {@code opts} (for hook tests).
     */
    public SshBridge(Hg hg, Map<String, Object> opts, Path dir, boolean withErrorChannel, io.github.search5.hg4j.server.HgServerPolicy policy)
            throws IOException {
        this.policy = policy;
        this.withErrorChannel = withErrorChannel;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.script = dir.resolve("sshrelay.py");
        Files.writeString(script, RELAY, StandardCharsets.UTF_8);
        Thread t = new Thread(() -> {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> accepted(hg, opts, s));
                } catch (IOException e) {
                    return;
                }
            }
        }, "ssh-bridge");
        t.setDaemon(true);
        t.start();
    }

    private static String readId(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            b.write(c);
        }
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    private void accepted(Hg hg, Map<String, Object> opts, Socket s) {
        try {
            InputStream raw = new BufferedInputStream(s.getInputStream());
            String id = readId(raw);
            if (id.startsWith("E")) {
                errSockets.computeIfAbsent(id.substring(1), k -> new CompletableFuture<>()).complete(s);
                return;
            }
            Socket errSocket = null;
            if (withErrorChannel) {
                errSocket = errSockets.computeIfAbsent(id.substring(1), k -> new CompletableFuture<>()).get(10, TimeUnit.SECONDS);
            }
            try (s) {
                session(hg, opts, raw, s, errSocket);
            } finally {
                if (errSocket != null) {
                    errSocket.close();
                }
            }
        } catch (Exception e) {
            failures.add(e);
        }
    }

    private static class Tee extends OutputStream {
        final OutputStream out;
        final ByteArrayOutputStream copy = new ByteArrayOutputStream();

        Tee(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (copy.size() < 65536) {
                copy.write(b, off, Math.min(len, 65536 - copy.size()));
            }
            out.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }
    }

    private void session(Hg hg, Map<String, Object> opts, InputStream raw, Socket s, Socket errSocket) throws IOException {
        ByteArrayOutputStream inCopy = new ByteArrayOutputStream();
        InputStream in = new InputStream() {
            @Override
            public int read() throws IOException {
                int c = raw.read();
                if (c >= 0 && inCopy.size() < 65536) {
                    inCopy.write(c);
                }
                return c;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = raw.read(b, off, len);
                if (n > 0 && inCopy.size() < 65536) {
                    inCopy.write(b, off, Math.min(n, 65536 - inCopy.size()));
                }
                return n;
            }
        };
        Tee out = new Tee(s.getOutputStream());
        Tee err = errSocket == null ? null : new Tee(errSocket.getOutputStream()) {
            @Override
            public void flush() throws IOException {
                super.flush();
                if (errorPause > 0) {
                    try {
                        Thread.sleep(errorPause);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        try {
            if (policy != null) {
                io.github.search5.hg4j.server.HgSshServer.Builder b = io.github.search5.hg4j.server.HgSshServer.builder(hg, policy)
                        .lfsServing(lfsServing);
                if (remoteAddress != null) {
                    b = b.remoteAddress(remoteAddress);
                }
                b.build().handle(in, out, err, false);
            } else {
                S06SshVectorTest.run(hg, opts, in, out, err);
            }
        } finally {
            transcripts.add("IN  " + show(inCopy.toByteArray()) + "\nOUT " + show(out.copy.toByteArray())
                    + (err == null ? "" : "\nERR " + show(err.copy.toByteArray())));
        }
        s.shutdownOutput();
        if (errSocket != null) {
            errSocket.shutdownOutput();
        }
    }

    private static String show(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1).replace("\n", "\\n").replace("\0", "\\0");
    }

    /** The value to pass as {@code --config ui.ssh=...}. */
    public String uiSsh() {
        return "python3 -I -B " + script + " " + server.getLocalPort() + (withErrorChannel ? " err" : "");
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException e) {
            // Ignored.
        }
        pool.shutdownNow();
    }
}
