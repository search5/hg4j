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

import jakarta.servlet.http.HttpServlet;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * Test-only hosts: a real servlet container (embedded Tomcat 11 or Jetty 12) that opens one plain and one TLS
 * connector together, and a small proxy that supports both CONNECT tunnelling and request forwarding. All of them
 * listen on ephemeral ports on 127.0.0.1.
 */
abstract class TlsHost implements AutoCloseable {
    abstract int plainPort();

    abstract int tlsPort();

    @Override
    public abstract void close() throws IOException;

    static TlsHost tomcat(HttpServlet servlet, Path baseDir, Path keystore, String protocols) throws Exception {
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toString());
        Connector plain = new Connector("HTTP/1.1");
        plain.setPort(0);
        plain.setProperty("address", "127.0.0.1");
        Connector tls = new Connector("HTTP/1.1");
        tls.setPort(0);
        tls.setProperty("address", "127.0.0.1");
        tls.setScheme("https");
        tls.setProperty("SSLEnabled", "true");
        SSLHostConfig hostConfig = new SSLHostConfig();
        if (protocols != null) {
            hostConfig.setProtocols(protocols);
        }
        SSLHostConfigCertificate cert = new SSLHostConfigCertificate(hostConfig, SSLHostConfigCertificate.Type.UNDEFINED);
        cert.setCertificateKeystoreFile(keystore.toString());
        cert.setCertificateKeystorePassword("changeit");
        cert.setCertificateKeystoreType("PKCS12");
        hostConfig.addCertificate(cert);
        tls.addSslHostConfig(hostConfig);
        tomcat.getService().addConnector(plain);
        tomcat.getService().addConnector(tls);
        tomcat.setConnector(plain);
        Context ctx = tomcat.addContext("", baseDir.toString());
        Wrapper wrapper = Tomcat.addServlet(ctx, "hg", servlet);
        wrapper.addMapping("/*");
        tomcat.start();
        int pp = plain.getLocalPort();
        int tp = tls.getLocalPort();
        return new TlsHost() {
            @Override
            int plainPort() {
                return pp;
            }

            @Override
            int tlsPort() {
                return tp;
            }

            @Override
            public void close() throws IOException {
                try {
                    tomcat.stop();
                    tomcat.destroy();
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
        };
    }

    static TlsHost jetty(HttpServlet servlet, Path keystore, String protocols) throws Exception {
        Server server = new Server();
        HttpConfiguration plainCfg = new HttpConfiguration();
        ServerConnector plain = new ServerConnector(server, new HttpConnectionFactory(plainCfg));
        plain.setHost("127.0.0.1");
        plain.setPort(0);
        HttpConfiguration tlsCfg = new HttpConfiguration(plainCfg);
        tlsCfg.addCustomizer(new SecureRequestCustomizer(false));
        SslContextFactory.Server ssl = new SslContextFactory.Server();
        ssl.setKeyStorePath(keystore.toString());
        ssl.setKeyStorePassword("changeit");
        ssl.setKeyStoreType("PKCS12");
        if (protocols != null) {
            ssl.setIncludeProtocols(protocols.split(","));
        }
        ServerConnector tls = new ServerConnector(server, new SslConnectionFactory(ssl, HttpVersion.HTTP_1_1.asString()),
                new HttpConnectionFactory(tlsCfg));
        tls.setHost("127.0.0.1");
        tls.setPort(0);
        server.addConnector(plain);
        server.addConnector(tls);
        ServletContextHandler handler = new ServletContextHandler("/");
        handler.addServlet(new ServletHolder("hg", servlet), "/*");
        server.setHandler(handler);
        server.start();
        int pp = plain.getLocalPort();
        int tp = tls.getLocalPort();
        return new TlsHost() {
            @Override
            int plainPort() {
                return pp;
            }

            @Override
            int tlsPort() {
                return tp;
            }

            @Override
            public void close() throws IOException {
                try {
                    server.stop();
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
        };
    }

    /**
     * A small proxy that supports {@code CONNECT host:port} tunnels and forwarding of absolute-URI requests. When
     * {@code credentials} (user and password) are set, a request without the matching
     * {@code Proxy-Authorization: Basic} header gets 407. {@code aliases} maps names known only to the proxy (for
     * example {@code hg.invalid:80}) to real addresses. The first line of every request received (the CONNECT line for
     * a tunnel) is recorded in {@link #seen}.
     */
    static final class Proxy implements AutoCloseable {
        final List<String> seen = Collections.synchronizedList(new ArrayList<>());
        final Map<String, InetSocketAddress> aliases = new LinkedHashMap<>();
        private final ServerSocket server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final String credentials;
        private volatile boolean closed;

        Proxy(String credentials) throws IOException {
            this.credentials = credentials;
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread t = new Thread(this::accept, "test-proxy");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void accept() {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> handle(s));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private static String line(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) >= 0 && c != '\n') {
                b.write(c);
            }
            if (c < 0 && b.size() == 0) {
                return null;
            }
            return b.toString(StandardCharsets.ISO_8859_1).replace("\r", "");
        }

        private InetSocketAddress target(String hostPort) {
            InetSocketAddress a = aliases.get(hostPort);
            if (a != null) {
                return a;
            }
            int i = hostPort.lastIndexOf(':');
            return new InetSocketAddress(hostPort.substring(0, i), Integer.parseInt(hostPort.substring(i + 1)));
        }

        private void handle(Socket client) {
            try (client) {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                String first = line(in);
                if (first == null) {
                    return;
                }
                seen.add(first);
                List<String> headers = new ArrayList<>();
                String h;
                while ((h = line(in)) != null && !h.isEmpty()) {
                    headers.add(h);
                }
                if (credentials != null) {
                    String want = "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
                    boolean ok = headers.stream().anyMatch(x -> x.toLowerCase(Locale.ROOT).startsWith("proxy-authorization:")
                            && x.substring(x.indexOf(':') + 1).strip().equals(want));
                    if (!ok) {
                        seen.add("407");
                        out.write(("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"p\"\r\n"
                                + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        return;
                    }
                }
                String[] parts = first.split(" ");
                if (parts[0].equals("CONNECT")) {
                    try (Socket up = new Socket()) {
                        up.connect(target(parts[1]), 5000);
                        out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        pipe(client, up);
                    }
                    return;
                }
                java.net.URI u = java.net.URI.create(parts[1]);
                int port = u.getPort() < 0 ? 80 : u.getPort();
                try (Socket up = new Socket()) {
                    up.connect(target(u.getHost() + ":" + port), 5000);
                    StringBuilder sb = new StringBuilder(parts[0]).append(' ').append(u.getRawPath().isEmpty() ? "/" : u.getRawPath());
                    if (u.getRawQuery() != null) {
                        sb.append('?').append(u.getRawQuery());
                    }
                    sb.append(" HTTP/1.1\r\n");
                    for (String x : headers) {
                        String l = x.toLowerCase(Locale.ROOT);
                        if (!l.startsWith("proxy-") && !l.startsWith("connection:")) {
                            sb.append(x).append("\r\n");
                        }
                    }
                    sb.append("Connection: close\r\n\r\n");
                    up.getOutputStream().write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                    up.getOutputStream().flush();
                    pipe(client, up);
                }
            } catch (IOException e) {
                // The test closed the connection
            }
        }

        private static void pipe(Socket a, Socket b) throws IOException {
            Thread t = new Thread(() -> copy(a, b));
            t.setDaemon(true);
            t.start();
            copy(b, a);
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static void copy(Socket from, Socket to) {
            try {
                byte[] buf = new byte[8192];
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException e) {
                // One side closed the connection
            } finally {
                try {
                    to.shutdownOutput();
                } catch (IOException e) {
                    // Already closed
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                server.close();
            } catch (IOException e) {
                // Ignored during shutdown
            }
            pool.shutdownNow();
        }
    }
}
