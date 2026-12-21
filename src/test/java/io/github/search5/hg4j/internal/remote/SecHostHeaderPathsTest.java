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

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.api.HostHeaderResolver;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * SEC (S08 R-30): with the {@code Host} header allowed on the JVM, the {@code Host} sent by requests to object and bundle URLs, their
 * redirects, IPv6 literals, and the proxy path. The property is a JVM startup option, so {@link #main} in a separate JVM sends the requests and records the headers it received.
 */
@Tag("serial")
class SecHostHeaderPathsTest {
    private static HttpServer server(String address, List<String> seen, String tag) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress(address, 0), 0);
        s.createContext("/", h -> {
            seen.add(tag + " " + h.getRequestURI().getPath() + " " + h.getRequestHeaders().getFirst("Host"));
            String to = h.getRequestURI().getQuery();
            if (h.getRequestURI().getPath().equals("/go") && to != null) {
                h.getResponseHeaders().set("Location", to);
                h.sendResponseHeaders(302, -1);
            } else {
                h.sendResponseHeaders(200, -1);
            }
            h.close();
        });
        s.start();
        return s;
    }

    private static HttpPeer peer(String url, ConfigSet config) throws Exception {
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.0/8").allow("::1").build();
        return new HttpPeer(RemoteUrl.parse(url), new AddressGuard(policy), new Watchdog(60_000, 20_000, () -> false), n -> { },
                u -> null, Duration.ofSeconds(10), Duration.ofSeconds(20), 1 << 20,
                RemoteSecurity.from(new EffectiveConfig(config, Map.of())));
    }

    private static void get(HttpPeer p, String url) throws Exception {
        try (InputStream in = p.open("GET", url, Map.of(), null, false)) {
            in.readAllBytes();
        }
    }

    public static void main(String[] args) throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer a = server("127.0.0.1", seen, "A");
        HttpServer six = server("::1", seen, "SIX");
        HttpServer proxy = server("127.0.0.1", seen, "PROXY");
        int pa = a.getAddress().getPort();
        int p6 = six.getAddress().getPort();
        try {
            try (HttpPeer p = peer("http://vhost.test:" + pa + "/", new ConfigSet())) {
                get(p, "http://vhost.test:" + pa + "/object");
                get(p, "http://vhost.test:" + pa + "/go?http://other.test:" + pa + "/after");
                get(p, "http://[::1]:" + p6 + "/six");
                get(p, "http://vhost.test:" + pa + "/go?http://[::1]:" + p6 + "/sixafter");
            }
            ConfigSet c = new ConfigSet();
            c.set("http_proxy", "host", "127.0.0.1:" + proxy.getAddress().getPort());
            c.set("http_proxy", "always", "yes");
            try (HttpPeer p = peer("http://vhost.test:1/", c)) {
                get(p, "http://vhost.test:1/viaproxy");
            }
        } finally {
            a.stop(0);
            six.stop(0);
            proxy.stop(0);
        }
        System.out.println("PORTS " + pa + " " + p6);
        seen.forEach(s -> System.out.println("SEEN " + s));
    }

    @Test
    void 객체_주소와_redirect_와_IPv6_와_proxy_의_Host_는_요청한_이름이다() throws Exception {
        Path work = SafeFiles.newTempDir("sechost");
        try {
            Path ext = work.resolve("ext");
            Files.createDirectories(ext.resolve("META-INF/services"));
            Files.writeString(ext.resolve("META-INF/services/java.net.spi.InetAddressResolverProvider"),
                    HostHeaderResolver.class.getName() + "\n");
            Process proc = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                    "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8",
                    "-Djdk.httpclient.allowRestrictedHeaders=host", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                    ext + java.io.File.pathSeparator + System.getProperty("java.class.path"), SecHostHeaderPathsTest.class.getName())
                    .redirectErrorStream(true).start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(proc.waitFor(120, TimeUnit.SECONDS)).isTrue();
            assertThat(proc.exitValue()).as(out).isZero();
            String[] ports = out.lines().filter(l -> l.startsWith("PORTS ")).findFirst().orElseThrow().split(" ");
            String a = ports[1];
            String six = ports[2];
            assertThat(out.lines().filter(l -> l.startsWith("SEEN ")).map(l -> l.substring(5)).toList()).containsExactly(
                    "A /object vhost.test:" + a,
                    "A /go vhost.test:" + a,
                    "A /after other.test:" + a,
                    "SIX /six [::1]:" + six,
                    "A /go vhost.test:" + a,
                    "SIX /sixafter [::1]:" + six,
                    "PROXY /viaproxy vhost.test:1");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
