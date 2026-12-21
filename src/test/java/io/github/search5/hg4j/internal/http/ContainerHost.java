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
import java.nio.file.Path;
import java.io.IOException;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http11.Http11NioProtocol;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

/**
 * Test-only host that deploys one servlet at the root of a real servlet container (embedded Tomcat 11, or Jetty 12 ee11) on a temporary 127.0.0.1 port.
 * Unlike {@link MiniContainer} (a hand-written fake), request parsing, body handling and connection management are those of the real container.
 */
abstract class ContainerHost implements AutoCloseable {
    abstract int port();

    @Override
    public abstract void close() throws IOException;

    /** Default configuration, which leaves the limit on the total size of request header lines unchanged. */
    static final int DEFAULT_HEADER_LIMIT = 0;

    static ContainerHost tomcat(HttpServlet servlet, Path baseDir, int headerLimit) throws Exception {
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toString());
        Connector connector = new Connector("HTTP/1.1");
        connector.setPort(0);
        connector.setProperty("address", "127.0.0.1");
        if (headerLimit > 0) {
            Http11NioProtocol protocol = (Http11NioProtocol) connector.getProtocolHandler();
            protocol.setMaxHttpRequestHeaderSize(headerLimit);
            protocol.setMaxHeaderCount(2000); // more than the default 100 headers gives a 400, and large getbundle arguments use many X-HgArg-N headers
        }
        tomcat.getService().addConnector(connector);
        tomcat.setConnector(connector);
        Context ctx = tomcat.addContext("", baseDir.toString());
        Wrapper wrapper = Tomcat.addServlet(ctx, "hg", servlet);
        wrapper.addMapping("/*");
        tomcat.start();
        int port = connector.getLocalPort();
        return new ContainerHost() {
            @Override
            int port() {
                return port;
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

    static ContainerHost jetty(HttpServlet servlet, int headerLimit) throws Exception {
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        connector.setHost("127.0.0.1");
        connector.setPort(0);
        if (headerLimit > 0) {
            HttpConfiguration cfg = connector.getConnectionFactory(HttpConnectionFactory.class).getHttpConfiguration();
            cfg.setRequestHeaderSize(headerLimit);
        }
        server.addConnector(connector);
        ServletContextHandler handler = new ServletContextHandler("/");
        handler.addServlet(new ServletHolder("hg", servlet), "/*");
        server.setHandler(handler);
        server.start();
        int port = connector.getLocalPort();
        return new ContainerHost() {
            @Override
            int port() {
                return port;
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
}
