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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * SEC (S08 R-24, R-90): credentials from the original request, and credential headers supplied by the remote's batch answer, are not
 * carried over when a redirect leads to a different origin (here, a server on another port). A redirect within the same origin keeps them.
 */
class SecCredentialForwardTest {
    private record Seen(String path, String authorization, String cookie, String proxyAuthorization, String keep) {}

    private static HttpServer server(List<Seen> seen, String redirectPath, String redirectTo) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", h -> {
            seen.add(new Seen(h.getRequestURI().getPath(), h.getRequestHeaders().getFirst("Authorization"),
                    h.getRequestHeaders().getFirst("Cookie"), h.getRequestHeaders().getFirst("Proxy-Authorization"),
                    h.getRequestHeaders().getFirst("X-Keep")));
            h.getRequestBody().readAllBytes();
            if (h.getRequestURI().getPath().equals(redirectPath)) {
                h.getResponseHeaders().set("Location", redirectTo);
                h.sendResponseHeaders(302, -1);
            } else {
                h.sendResponseHeaders(200, 2);
                h.getResponseBody().write("ok".getBytes(StandardCharsets.US_ASCII));
            }
            h.close();
        });
        s.start();
        return s;
    }

    private static HttpPeer peer(String url) throws Exception {
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.0/8").build();
        return new HttpPeer(RemoteUrl.parse(url), new AddressGuard(policy), new Watchdog(60_000, 20_000, () -> false), n -> { },
                u -> null, Duration.ofSeconds(10), Duration.ofSeconds(20), 1 << 20,
                RemoteSecurity.from(new EffectiveConfig(new ConfigSet(), Map.of())));
    }

    private static void drain(InputStream in) throws Exception {
        try (in) {
            in.readAllBytes();
        }
    }

    @Test
    void 호출자가_준_자격_머리는_다른_origin_의_redirect_에_따라가지_않는다() throws Exception {
        List<Seen> other = new CopyOnWriteArrayList<>();
        HttpServer b = server(other, "/none", "");
        List<Seen> first = new CopyOnWriteArrayList<>();
        String to = "http://127.0.0.1:" + b.getAddress().getPort() + "/stolen";
        HttpServer a = server(first, "/obj", to);
        try (HttpPeer p = peer("http://u:secretpw@127.0.0.1:" + a.getAddress().getPort() + "/")) {
            Map<String, String> h = Map.of("authorization", "Basic c2VjcmV0", "Cookie", "s=1", "Proxy-Authorization", "Basic eA==",
                    "X-Keep", "1");
            drain(p.open("GET", "http://127.0.0.1:" + a.getAddress().getPort() + "/obj", h, null, true));
            assertThat(first).hasSize(1);
            assertThat(first.get(0).authorization()).isNotNull();
            assertThat(other).hasSize(1);
            assertThat(other.get(0).authorization()).isNull();
            assertThat(other.get(0).cookie()).isNull();
            assertThat(other.get(0).proxyAuthorization()).isNull();
            assertThat(other.get(0).keep()).isNull();
            assertThat(first.get(0).keep()).isEqualTo("1");
        } finally {
            a.stop(0);
            b.stop(0);
        }
    }

    @Test
    void 같은_origin_의_redirect_에는_머리가_남고_되돌아와도_다른_origin_을_거치면_남지_않는다() throws Exception {
        List<Seen> first = new CopyOnWriteArrayList<>();
        HttpServer a = server(first, "/obj", "/moved");
        List<Seen> back = new CopyOnWriteArrayList<>();
        HttpServer c = server(back, "/none", "");
        try (HttpPeer p = peer("http://127.0.0.1:" + a.getAddress().getPort() + "/")) {
            drain(p.open("GET", "http://127.0.0.1:" + a.getAddress().getPort() + "/obj", Map.of("Authorization", "Basic c2VjcmV0"),
                    null, false));
            assertThat(first).extracting(Seen::authorization).containsExactly("Basic c2VjcmV0", "Basic c2VjcmV0");
        } finally {
            a.stop(0);
            c.stop(0);
        }
        // a -> b -> a: once a different origin has been visited, the credentials are not attached again even when the first origin is reached again
        List<Seen> a2 = new CopyOnWriteArrayList<>();
        List<Seen> b2 = new CopyOnWriteArrayList<>();
        HttpServer first2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String firstUrl = "http://127.0.0.1:" + first2.getAddress().getPort();
        HttpServer second = server(b2, "/hop", firstUrl + "/end");
        first2.createContext("/", h -> {
            a2.add(new Seen(h.getRequestURI().getPath(), h.getRequestHeaders().getFirst("Authorization"), null, null, null));
            if (h.getRequestURI().getPath().equals("/start")) {
                h.getResponseHeaders().set("Location", "http://127.0.0.1:" + second.getAddress().getPort() + "/hop");
                h.sendResponseHeaders(302, -1);
            } else {
                h.sendResponseHeaders(200, -1);
            }
            h.close();
        });
        first2.start();
        try (HttpPeer p = peer(firstUrl + "/")) {
            drain(p.open("GET", firstUrl + "/start", Map.of("Authorization", "Basic c2VjcmV0"), null, false));
            assertThat(a2).extracting(Seen::authorization).containsExactly("Basic c2VjcmV0", null);
            assertThat(b2).extracting(Seen::authorization).containsExactly((String) null);
        } finally {
            first2.stop(0);
            second.stop(0);
        }
    }

    @Test
    void 설정에서_온_자격은_redirect_로_간_다른_origin_의_401_에_붙지_않는다() throws Exception {
        List<String> other = new CopyOnWriteArrayList<>();
        HttpServer b = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        b.createContext("/", h -> {
            other.add(String.valueOf(h.getRequestHeaders().getFirst("Authorization")));
            h.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"x\"");
            h.sendResponseHeaders(401, -1);
            h.close();
        });
        b.start();
        List<Seen> first = new CopyOnWriteArrayList<>();
        HttpServer a = server(first, "/obj", "http://127.0.0.1:" + b.getAddress().getPort() + "/stolen");
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.0/8").build();
        String origin = "http://127.0.0.1:" + a.getAddress().getPort();
        try (HttpPeer p = new HttpPeer(RemoteUrl.parse(origin + "/"), new AddressGuard(policy),
                new Watchdog(60_000, 20_000, () -> false), n -> { }, u -> new Login("u", "secretpw"), Duration.ofSeconds(10),
                Duration.ofSeconds(20), 1 << 20, RemoteSecurity.from(new EffectiveConfig(new ConfigSet(), Map.of())))) {
            assertThatThrownBy(() -> p.open("GET", origin + "/obj", Map.of(), null, true)).isInstanceOf(RemoteException.class);
            assertThat(other).containsExactly("null");
        } finally {
            a.stop(0);
            b.stop(0);
        }
    }

    @Test
    void 객체_주소에_사용자_정보가_있으면_거절하고_글에_비밀번호가_없다() throws Exception {
        try (HttpPeer p = peer("http://127.0.0.1:1/")) {
            for (String bad : new String[] {"http://u:secretpw@127.0.0.1:1/x", "http://u:secret pw@127.0.0.1:1/x",
                "ftp://u:secretpw@h/x", "http://u:secretpw@[bad/x"}) {
                assertThatThrownBy(() -> p.open("GET", bad, Map.of(), null, false)).isInstanceOf(RemoteException.class)
                        .satisfies(e -> {
                            for (Throwable t = e; t != null; t = t.getCause()) {
                                assertThat(String.valueOf(t.getMessage())).doesNotContain("secret");
                            }
                        });
            }
        }
    }
}
