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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;

/** S08 R-24: when a wire request to an https remote is redirected to a different https origin, the original credentials do not follow it. */
class SecHttpsRedirectLoginTest {
    private static HttpsServer server(SSLContext tls, List<String> seen, String redirectTo) throws Exception {
        HttpsServer s = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setHttpsConfigurator(new HttpsConfigurator(tls));
        s.createContext("/", h -> {
            seen.add(String.valueOf(h.getRequestHeaders().getFirst("Authorization")));
            if (redirectTo == null) {
                h.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"x\"");
                h.sendResponseHeaders(401, -1);
            } else if (h.getRequestHeaders().getFirst("Authorization") == null) {
                h.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"x\"");
                h.sendResponseHeaders(401, -1); // first challenge so the client attaches credentials, and only then redirect
            } else {
                h.getResponseHeaders().set("Location", redirectTo + "?" + h.getRequestURI().getRawQuery());
                h.sendResponseHeaders(302, -1);
            }
            h.close();
        });
        s.start();
        return s;
    }

    @Test
    void theLoginIsNotSentToAnotherHttpsOrigin() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        try (TlsFx fx = TlsFx.open(false)) {
            Path ks = fx.dir.resolve("server.p12");
            KeyStore store = KeyStore.getInstance("PKCS12");
            char[] pass = "changeit".toCharArray();
            try (InputStream in = Files.newInputStream(ks)) {
                store.load(in, pass);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, pass);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(kmf.getKeyManagers(), null, null);
            List<String> first = new CopyOnWriteArrayList<>();
            List<String> other = new CopyOnWriteArrayList<>();
            HttpsServer b = server(tls, other, null);
            HttpsServer a = server(tls, first, "https://127.0.0.1:" + b.getAddress().getPort() + "/");
            try (Hg h = fx.client("[web]\ncacerts = " + fx.caPem)) {
                assertThatThrownBy(() -> h.pull().setSource("https://u:pw@127.0.0.1:" + a.getAddress().getPort() + "/").call())
                        .hasMessageContaining("authorization");
                assertThat(first).anyMatch(v -> v.startsWith("Basic "));
                assertThat(other).isNotEmpty().allMatch("null"::equals);
            } finally {
                a.stop(0);
                b.stop(0);
            }
        }
    }
}
