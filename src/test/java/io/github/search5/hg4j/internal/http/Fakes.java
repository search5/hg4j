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

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Fake servlet request and response for tests; {@code service} is called directly without a container, and any method the server must not call fails with {@link AssertionError}. */
final class Fakes {
    private Fakes() {}

    /** Fake request; the body counts how many bytes have been read. */
    static final class Req {
        final String method;
        final String uri;
        final String query;
        final Map<String, String> headers = new LinkedHashMap<>();
        final Map<String, Object> attrs = new ConcurrentHashMap<>();
        InputStream bodyStream = new ByteArrayInputStream(new byte[0]);
        volatile long bodyBytesRead;
        String remoteUser;
        boolean secure;
        String remoteAddr = "127.0.0.1";
        final String[] contextAndServlet = {"", ""};

        Req(String method, String uri, String query) {
            this.method = method;
            this.uri = uri;
            this.query = query;
        }

        Req header(String k, String v) {
            headers.put(k.toLowerCase(Locale.ROOT), v);
            return this;
        }

        Req body(byte[] b) {
            this.bodyStream = new ByteArrayInputStream(b);
            return this;
        }

        Req body(InputStream b) {
            this.bodyStream = b;
            return this;
        }

        HttpServletRequest proxy() {
            ServletInputStream sin = new ServletInputStream() {
                @Override
                public int read() throws IOException {
                    int c = bodyStream.read();
                    if (c >= 0) {
                        bodyBytesRead++;
                    }
                    return c;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = bodyStream.read(b, off, len);
                    if (n > 0) {
                        bodyBytesRead += n;
                    }
                    return n;
                }

                @Override
                public boolean isFinished() {
                    return false;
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
            InvocationHandler ih = (p, m, a) -> switch (m.getName()) {
                case "getMethod" -> method;
                case "getRequestURI" -> uri;
                case "getQueryString" -> query;
                case "getContextPath" -> contextAndServlet[0];
                case "getServletPath" -> contextAndServlet[1];
                case "getHeader" -> headers.get(((String) a[0]).toLowerCase(Locale.ROOT));
                case "getInputStream" -> sin;
                case "getRemoteAddr" -> remoteAddr;
                case "getRemoteUser" -> remoteUser;
                case "isSecure" -> secure;
                case "getAttribute" -> attrs.get((String) a[0]);
                case "setAttribute" -> {
                    if (a[1] == null) {
                        attrs.remove((String) a[0]);
                    } else {
                        attrs.put((String) a[0], a[1]);
                    }
                    yield null;
                }
                case "toString" -> "FakeRequest " + method + " " + uri;
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> throw new AssertionError("서버가 부르면 안 되는 요청 메서드: " + m.getName());
            };
            return (HttpServletRequest) Proxy.newProxyInstance(Fakes.class.getClassLoader(), new Class<?>[] {HttpServletRequest.class}, ih);
        }
    }

    /** Fake response that records the status, headers and body, and lets the output stream be replaced. */
    static final class Res {
        volatile int status = 200;
        final Map<String, String> headers = new LinkedHashMap<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        OutputStream sink = body;
        volatile boolean outputRequested;

        HttpServletResponse proxy() {
            ServletOutputStream sos = new ServletOutputStream() {
                @Override
                public void write(int b) throws IOException {
                    sink.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    sink.write(b, off, len);
                }

                @Override
                public void flush() throws IOException {
                    sink.flush();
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
            InvocationHandler ih = (p, m, a) -> switch (m.getName()) {
                case "setStatus" -> {
                    status = (Integer) a[0];
                    yield null;
                }
                case "getStatus" -> status;
                case "setHeader", "addHeader" -> {
                    headers.put(((String) a[0]).toLowerCase(Locale.ROOT), String.valueOf(a[1]));
                    yield null;
                }
                case "setContentType" -> {
                    headers.put("content-type", (String) a[0]);
                    yield null;
                }
                case "setContentLength", "setContentLengthLong" -> {
                    headers.put("content-length", String.valueOf(a[0]));
                    yield null;
                }
                case "getOutputStream" -> {
                    outputRequested = true;
                    yield sos;
                }
                case "flushBuffer", "isCommitted" -> false;
                case "toString" -> "FakeResponse";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> throw new AssertionError("서버가 부르면 안 되는 응답 메서드: " + m.getName());
            };
            return (HttpServletResponse) Proxy.newProxyInstance(Fakes.class.getClassLoader(), new Class<?>[] {HttpServletResponse.class}, ih);
        }

        String text() {
            return new String(body.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }

    /** Stream that throws {@link IOException} after the first {@code okBytes} bytes have been written, simulating a client that hung up. */
    static OutputStream failingAfter(int okBytes) {
        return new OutputStream() {
            int written;

            @Override
            public void write(int b) throws IOException {
                if (written++ >= okBytes) {
                    throw new IOException("client went away");
                }
            }
        };
    }

    static List<String[]> headers(String... kv) {
        List<String[]> l = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) {
            l.add(new String[] {kv[i], kv[i + 1]});
        }
        return l;
    }

    static Map<String, String> emptyMap() {
        return Collections.emptyMap();
    }
}
