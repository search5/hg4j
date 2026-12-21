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
 * 시험 전용: 실제 hg 클라이언트가 {@code ui.ssh} 로 걸어 우리 JVM 의 {@code HgSshServer} 와 SSH 프로토콜로 말하게 하는 장치. 서버 프로세스
 * 대신 표준 입출력(과 선택으로 표준 오류)을 127.0.0.1 임시 포트의 TCP 에 잇는 작은 래퍼 스크립트(mktemp 폴더 안)를 {@code ui.ssh} 로
 * 건다. TCP 접속 하나가 SSH 세션 하나이고, {@code withErrorChannel} 이면 두 번째 접속이 오류 채널이다(실제 ssh 의 stderr). 제품 코드는
 * 외부 명령을 실행하지 않는다.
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
    /** 접속을 처리하다 난 예외(시험이 확인한다). */
    public final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
    /** 세션마다 받은 바이트와 보낸 바이트(진단용; 앞 64 KiB 까지). */
    public final List<String> transcripts = Collections.synchronizedList(new ArrayList<>());

    private final io.github.search5.hg4j.server.HgServerPolicy policy;
    private volatile io.github.search5.hg4j.server.LfsServing lfsServing = io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG;

    private volatile String remoteAddress;
    private volatile long errorPause;

    /** 오류 채널의 flush 마다 잠시 쉰다: 클라이언트가 서버의 쓰기 조각을 하나씩 읽게 만든다. */
    public SshBridge pauseAfterErrorFlush(long millis) {
        this.errorPause = millis;
        return this;
    }

    /** 훅의 HG_URL 에 쓸 클라이언트 주소(S03 D-9; 정책이 있는 생성자에서만 적용). */
    public SshBridge remoteAddress(String address) {
        this.remoteAddress = address;
        return this;
    }

    /** 서버의 LFS 처리 여부(S09 L-24, L-43; 정책이 있는 생성자에서만 적용). */
    public SshBridge lfsServing(io.github.search5.hg4j.server.LfsServing serving) {
        this.lfsServing = serving;
        return this;
    }

    public SshBridge(Hg hg, Map<String, Object> opts, Path dir, boolean withErrorChannel) throws IOException {
        this(hg, opts, dir, withErrorChannel, null);
    }

    /** {@code policy} 가 있으면 {@code opts} 의 정책 대신 그것으로 서버를 만든다(훅 시험용). */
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

    /** {@code --config ui.ssh=...} 에 줄 값. */
    public String uiSsh() {
        return "python3 -I -B " + script + " " + server.getLocalPort() + (withErrorChannel ? " err" : "");
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException e) {
            // 무시
        }
        pool.shutdownNow();
    }
}
