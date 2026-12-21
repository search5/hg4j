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
package io.github.search5.hg4j.api;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The body of {@link HostHeaderPropertyTest}, run in a separate JVM: it records the {@code Host} header received by a fake HTTP server, pulls from a named
 * plain-http source, and writes {@code HOST=<value>} and {@code PORT=<port>} to standard output. The JDK {@code HttpClient} reads the property when its class is
 * initialized, so the property can only be set through JVM start-up options.
 */
public final class HostHeaderChild {
    private HostHeaderChild() {}

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory(Path.of(args[0]), "hostchild");
        List<String> hosts = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", h -> {
            hosts.add(String.valueOf(h.getRequestHeaders().getFirst("Host")));
            h.getRequestBody().readAllBytes();
            h.sendResponseHeaders(404, -1);
            h.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.0/8").build()).build();
            try (Hg dst = Hg.init().setDirectory(work.resolve("dst")).setOptions(OpenOptions.defaults().environment(env)).call()) {
                try {
                    dst.pull().setSource("http://" + args[1] + ":" + port + "/").call();
                } catch (Exception expected) {
                    // the fake server answers every request with 404; only the received headers matter
                }
                if (args.length > 2) {
                    // late setting: turned on after the first request has made the JDK read the property
                    System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
                    try {
                        dst.pull().setSource("http://" + args[1] + ":" + port + "/").call();
                    } catch (Exception expected) {
                        // same as above
                    }
                }
            }
        } finally {
            server.stop(0);
        }
        System.out.println("PORT=" + port);
        for (String h : hosts) {
            System.out.println("HOST=" + h);
        }
    }
}
