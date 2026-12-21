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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A TCP relay on 127.0.0.1 for tests (V27). It can slow the direction from server to client, cut the connection after a
 * given number of bytes, or stop forwarding after a given number of bytes while keeping the connection open. It relays
 * one connection and finishes when that is closed (create a new one per test).
 */
final class TcpProxy implements AutoCloseable {
    final int port;
    /** Number of bytes forwarded from the server to the client. */
    final AtomicLong down = new AtomicLong();
    private final ServerSocket server;
    private final int target;
    private final long bytesPerSecond;
    private final long cutAfter;
    private final long stallAfter;
    private volatile Socket client;
    private volatile Socket upstream;

    /**
     * @param target the port of the real server to relay to
     * @param bytesPerSecond 0 means no throttling
     * @param cutAfter a negative value means never cut
     * @param stallAfter a negative value means never stall
     */
    TcpProxy(int target, long bytesPerSecond, long cutAfter, long stallAfter) throws IOException {
        this.target = target;
        this.bytesPerSecond = bytesPerSecond;
        this.cutAfter = cutAfter;
        this.stallAfter = stallAfter;
        server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        Thread t = new Thread(this::accept, "tcp-proxy");
        t.setDaemon(true);
        t.start();
    }

    private void accept() {
        try {
            client = server.accept();
            upstream = new Socket("127.0.0.1", target);
            Thread up = new Thread(() -> pipe(client, upstream, false), "tcp-proxy-up");
            up.setDaemon(true);
            up.start();
            pipe(upstream, client, true);
        } catch (IOException e) {
            closeBoth();
        }
    }

    private void pipe(Socket from, Socket to, boolean downstream) {
        byte[] buf = new byte[8192];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (downstream) {
                    long sent = down.get();
                    if (cutAfter >= 0 && sent + n > cutAfter) {
                        int part = (int) Math.max(0, cutAfter - sent);
                        out.write(buf, 0, part);
                        out.flush();
                        down.addAndGet(part);
                        closeBoth();
                        return;
                    }
                    if (stallAfter >= 0 && sent >= stallAfter) {
                        Thread.sleep(Long.MAX_VALUE);
                    }
                    if (bytesPerSecond > 0) {
                        Thread.sleep(Math.max(1, n * 1000L / bytesPerSecond));
                    }
                    down.addAndGet(n);
                }
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // One side has closed.
        } finally {
            if (!downstream || cutAfter < 0) {
                closeBoth();
            }
        }
    }

    private void closeBoth() {
        for (Socket s : new Socket[] {client, upstream}) {
            if (s != null) {
                try {
                    s.close();
                } catch (IOException e) {
                    // Ignored.
                }
            }
        }
    }

    @Override
    public void close() {
        closeBoth();
        try {
            server.close();
        } catch (IOException e) {
            // Ignored.
        }
    }
}
