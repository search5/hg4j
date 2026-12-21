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
package io.github.search5.hg4j.internal.http;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.ReadListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal servlet container for tests (ephemeral port on 127.0.0.1, no extra dependencies). It parses the request line, headers and body (Content-Length and chunked) and
 * passes them on as a fake {@link HttpServletRequest}; a response without Content-Length is streamed as chunked. If the servlet throws after the status has
 * already been sent, the connection is dropped without the final chunk, as real containers do (S06 T-29). Any request body left after handling is read and discarded (T-23).
 * Methods the server must not call ({@code getParameter*}, {@code getSession} and so on) throw {@link AssertionError} (T-5, T-8).
 */
public final class MiniContainer implements AutoCloseable {
    /** Servlet position. */
    public interface Servlet {
        void service(HttpServletRequest request, HttpServletResponse response) throws IOException;
    }

    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Servlet servlet;
    private final String contextPath;
    private final String servletPath;
    final AtomicInteger served = new AtomicInteger();
    final List<Throwable> servletFailures = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean closed;

    public MiniContainer(Servlet servlet) throws IOException {
        this(servlet, "", "");
    }

    MiniContainer(Servlet servlet, String contextPath, String servletPath) throws IOException {
        this.servlet = servlet;
        this.contextPath = contextPath;
        this.servletPath = servletPath;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::acceptLoop, "mini-container");
        t.setDaemon(true);
        t.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket s = server.accept();
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                return;
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException e) {
            // ignore close failures
        }
        // Wait for in-flight requests to finish, so that the server's cleanup (deleting temporary receive files) does not overlap with the
        // test directory deletion that follows. Threads that are cleaning up are not interrupted right away; only handlers that stay blocked for long are interrupted.
        pool.shutdown();
        try {
            if (!pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) {
                pool.shutdownNow();
                pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ reading the request

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                break;
            }
            b.write(c);
        }
        if (c < 0 && b.size() == 0) {
            return null;
        }
        byte[] x = b.toByteArray();
        int n = x.length;
        if (n > 0 && x[n - 1] == '\r') {
            n--;
        }
        return new String(x, 0, n, StandardCharsets.ISO_8859_1);
    }

    /** Body stream: known length, chunked, or no body. */
    private static final class Body extends InputStream {
        private final InputStream in;
        private final boolean chunked;
        private long left;
        private boolean done;
        private long total;

        Body(InputStream in, long length, boolean chunked) {
            this.in = in;
            this.chunked = chunked;
            this.left = length;
            this.done = !chunked && length <= 0;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done || len == 0) {
                return done ? -1 : 0;
            }
            if (chunked) {
                if (left == 0) {
                    String line = readLine(in);
                    if (line == null) {
                        throw new IOException("truncated chunked body");
                    }
                    left = Long.parseLong(line.split(";")[0].trim(), 16);
                    if (left == 0) {
                        while (true) {
                            String t = readLine(in);
                            if (t == null || t.isEmpty()) {
                                break;
                            }
                        }
                        done = true;
                        return -1;
                    }
                }
                int n = in.read(b, off, (int) Math.min(len, left));
                if (n < 0) {
                    throw new IOException("truncated chunked body");
                }
                left -= n;
                total += n;
                if (left == 0) {
                    readLine(in);
                }
                return n;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                done = true;
                return -1;
            }
            left -= n;
            total += n;
            if (left == 0) {
                done = true;
            }
            return n;
        }

        void drain() throws IOException {
            byte[] buf = new byte[65536];
            while (read(buf, 0, buf.length) >= 0) {
                // discard
            }
        }
    }

    private void handle(Socket s) {
        try (s) {
            s.setSoTimeout(30000);
            InputStream in = new java.io.BufferedInputStream(s.getInputStream(), 65536);
            OutputStream rawOut = s.getOutputStream();
            String line = readLine(in);
            if (line == null) {
                return;
            }
            String[] parts = line.split(" ", 3);
            if (parts.length < 2) {
                rawOut.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
            String method = parts[0];
            String target = parts[1];
            Map<String, List<String>> headers = new LinkedHashMap<>();
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int c = h.indexOf(':');
                if (c > 0) {
                    headers.computeIfAbsent(h.substring(0, c).trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                            .add(h.substring(c + 1).trim());
                }
            }
            String te = first(headers, "transfer-encoding");
            String cl = first(headers, "content-length");
            Body body = new Body(in, cl == null ? 0 : Long.parseLong(cl), te != null && te.toLowerCase(Locale.ROOT).contains("chunked"));
            String path = target;
            String query = null;
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            Response resp = new Response(rawOut, method.equals("HEAD"));
            HttpServletRequest req = request(s, method, path, query, headers, body);
            boolean failed = false;
            try {
                servlet.service(req, resp.proxy());
                served.incrementAndGet();
            } catch (IOException | RuntimeException | Error e) {
                servletFailures.add(e);
                failed = true;
            }
            if (failed) {
                if (!resp.committed) {
                    rawOut.write("HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                }
                return; // if the status was already sent, drop the connection without the final chunk
            }
            try {
                body.drain();
            } catch (IOException e) {
                // the client did not manage to send the whole body
            }
            resp.finish();
        } catch (IOException e) {
            // connection error
        }
    }

    private static String first(Map<String, List<String>> headers, String name) {
        List<String> v = headers.get(name);
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    private HttpServletRequest request(Socket s, String method, String path, String query, Map<String, List<String>> headers,
            Body body) {
        Map<String, Object> attrs = new ConcurrentHashMap<>();
        ServletInputStream sin = new ServletInputStream() {
            @Override
            public int read() throws IOException {
                return body.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return body.read(b, off, len);
            }

            @Override
            public boolean isFinished() {
                return body.done;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener l) {
                throw new UnsupportedOperationException();
            }
        };
        InvocationHandler ih = (proxy, m, a) -> switch (m.getName()) {
            case "getMethod" -> method;
            case "getRequestURI" -> path;
            case "getQueryString" -> query;
            case "getContextPath" -> contextPath;
            case "getServletPath" -> servletPath;
            case "getPathInfo" -> null;
            case "getHeader" -> first(headers, ((String) a[0]).toLowerCase(Locale.ROOT));
            case "getHeaders" -> Collections.enumeration(headers.getOrDefault(((String) a[0]).toLowerCase(Locale.ROOT), List.of()));
            case "getHeaderNames" -> Collections.enumeration(headers.keySet());
            case "getInputStream" -> sin;
            case "getRemoteAddr" -> "127.0.0.1";
            case "getRemoteUser" -> null;
            case "isSecure" -> false;
            case "getScheme" -> "http";
            case "getProtocol" -> "HTTP/1.1";
            case "getContentLength" -> -1;
            case "getContentType" -> first(headers, "content-type");
            case "getAttribute" -> attrs.get((String) a[0]);
            case "setAttribute" -> {
                if (a[1] == null) {
                    attrs.remove((String) a[0]);
                } else {
                    attrs.put((String) a[0], a[1]);
                }
                yield null;
            }
            case "removeAttribute" -> attrs.remove((String) a[0]);
            case "toString" -> "MiniRequest " + method + " " + path;
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == a[0];
            default -> throw new AssertionError("서버가 부르면 안 되는 요청 메서드: " + m.getName());
        };
        return (HttpServletRequest) Proxy.newProxyInstance(MiniContainer.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, ih);
    }

    // ------------------------------------------------------------------ response

    private static final class Response {
        private final OutputStream raw;
        private final boolean head;
        private int status = 200;
        private final Map<String, List<String>> out = new LinkedHashMap<>();
        private long length = -1;
        volatile boolean committed;
        private boolean chunkedOut;
        private ServletOutputStream stream;

        Response(OutputStream raw, boolean head) {
            this.raw = raw;
            this.head = head;
        }

        private static final String[] STATUS_TEXT = {};

        private void commit() throws IOException {
            if (committed) {
                return;
            }
            committed = true;
            StringBuilder sb = new StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
            out.forEach((k, vs) -> vs.forEach(v -> sb.append(k).append(": ").append(v).append("\r\n")));
            if (length >= 0) {
                sb.append("Content-Length: ").append(length).append("\r\n");
            } else if (!head) {
                sb.append("Transfer-Encoding: chunked\r\n");
                chunkedOut = true;
            }
            sb.append("Connection: close\r\n\r\n");
            raw.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        }

        private static String reason(int s) {
            return switch (s) {
                case 200 -> "OK";
                case 400 -> "Bad Request";
                case 401 -> "Unauthorized";
                case 403 -> "Forbidden";
                case 404 -> "Not Found";
                case 405 -> "Method Not Allowed";
                case 413 -> "Payload Too Large";
                case 500 -> "Internal Server Error";
                case 503 -> "Service Unavailable";
                default -> "Status";
            };
        }

        void finish() throws IOException {
            commit();
            if (chunkedOut) {
                raw.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            raw.flush();
        }

        HttpServletResponse proxy() {
            stream = new ServletOutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    commit();
                    if (head || len == 0) {
                        return;
                    }
                    if (chunkedOut) {
                        raw.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        raw.write(b, off, len);
                        raw.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    } else {
                        raw.write(b, off, len);
                    }
                }

                @Override
                public void flush() throws IOException {
                    commit();
                    raw.flush();
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener l) {
                    throw new UnsupportedOperationException();
                }
            };
            InvocationHandler ih = (proxy, m, a) -> switch (m.getName()) {
                case "setStatus" -> {
                    status = (Integer) a[0];
                    yield null;
                }
                case "getStatus" -> status;
                case "setHeader" -> {
                    out.put((String) a[0], new ArrayList<>(List.of(String.valueOf(a[1]))));
                    yield null;
                }
                case "addHeader" -> {
                    out.computeIfAbsent((String) a[0], k -> new ArrayList<>()).add(String.valueOf(a[1]));
                    yield null;
                }
                case "setContentType" -> {
                    out.put("Content-Type", new ArrayList<>(List.of((String) a[0])));
                    yield null;
                }
                case "setContentLength" -> {
                    length = (Integer) a[0];
                    yield null;
                }
                case "setContentLengthLong" -> {
                    length = (Long) a[0];
                    yield null;
                }
                case "getOutputStream" -> stream;
                case "flushBuffer" -> {
                    stream.flush();
                    yield null;
                }
                case "isCommitted" -> committed;
                case "resetBuffer" -> {
                    // this fake sends on the first write, so there is nothing to discard before then
                    if (committed) {
                        throw new IllegalStateException("committed");
                    }
                    yield null;
                }
                case "toString" -> "MiniResponse";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == a[0];
                default -> throw new AssertionError("서버가 부르면 안 되는 응답 메서드: " + m.getName());
            };
            return (HttpServletResponse) Proxy.newProxyInstance(MiniContainer.class.getClassLoader(),
                    new Class<?>[] {HttpServletResponse.class}, ih);
        }
    }
}
