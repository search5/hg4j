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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import vectors.SafeFiles;

/**
 * 시험 전용: 저장소 하나(정답 {@code W1-linear}, 개정 5개)를 TLS 와 평문 연결을 함께 연 실제 컨테이너 뒤에 두고, 시험이 만든 CA 와
 * 서버 인증서, 우리 pull 클라이언트가 될 빈 저장소를 준다. 전부 mktemp 폴더 아래이고 닫으면 지운다.
 */
final class TlsFx implements AutoCloseable {
    /** push_ssl 을 기본(참)으로 둔 서버 설정. */
    static final String RC_PUSH_SSL = "[web]\nallow-push = *\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";
    static final String RC_PLAIN_PUSH = ServerFixture.BASE_RC;

    /** hg 는 IP 주소 SAN 을 보지 않고 DNS 항목의 글만 호스트와 견주므로 둘 다 싣는다(JDK 는 IP 항목을 본다). */
    static final List<String> DEFAULT_SANS = List.of("IP:127.0.0.1", "DNS:127.0.0.1");

    final Path dir;
    final Path repo;
    final Hg hg;
    final ContainerApp app;
    final TlsHost host;
    final TlsCerts.Identity ca;
    final TlsCerts.Identity server;
    final TlsCerts.Identity otherCa;
    final Path caPem;
    final Path otherCaPem;
    private int clients;

    private TlsFx(Path dir, Path repo, Hg hg, ContainerApp app, TlsHost host, TlsCerts.Identity ca, TlsCerts.Identity server,
            TlsCerts.Identity otherCa) throws IOException {
        this.dir = dir;
        this.repo = repo;
        this.hg = hg;
        this.app = app;
        this.host = host;
        this.ca = ca;
        this.server = server;
        this.otherCa = otherCa;
        this.caPem = TlsCerts.writePem(dir.resolve("ca.pem"), ca);
        this.otherCaPem = TlsCerts.writePem(dir.resolve("other-ca.pem"), otherCa);
    }

    /** 서버 인증서가 {@code IP:127.0.0.1} 을 담고 CA 가 서명한 기본 서버(Tomcat). */
    static TlsFx open(boolean jetty) throws Exception {
        return open(jetty, DEFAULT_SANS, null, RC_PUSH_SSL, false);
    }

    static TlsFx open(boolean jetty, List<String> sans, String protocols, String serverRc, boolean expired) throws Exception {
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", serverRc), S06Scenes.repos());
        Path dir = repo.getParent();
        Hg hg = null;
        TlsHost host = null;
        try {
            TlsCerts.Identity ca = TlsCerts.ca("hg4j test ca");
            TlsCerts.Identity server = expired ? TlsCerts.expiredServer(ca, "hg4j test server", sans)
                    : TlsCerts.server(ca, "hg4j test server", sans);
            TlsCerts.Identity other = TlsCerts.ca("hg4j other ca");
            Path ks = TlsCerts.keystore(dir.resolve("server.p12"), server);
            hg = Hg.open(repo, OpenOptions.defaults());
            ContainerApp app = new ContainerApp(hg, HgServerPolicy.defaults(), LfsServing.FOLLOW_CONFIG);
            Path base = Files.createDirectories(dir.resolve("container"));
            host = jetty ? TlsHost.jetty(app, ks, protocols) : TlsHost.tomcat(app, base, ks, protocols);
            return new TlsFx(dir, repo, hg, app, host, ca, server, other);
        } catch (Exception | Error e) {
            if (host != null) {
                host.close();
            }
            if (hg != null) {
                hg.close();
            }
            SafeFiles.deleteTree(dir);
            throw e;
        }
    }

    String tlsUrl() {
        return "https://127.0.0.1:" + host.tlsPort() + "/";
    }

    String tlsUrl(String user) {
        return "https://" + user + ":pw@127.0.0.1:" + host.tlsPort() + "/";
    }

    String plainUrl() {
        return "http://127.0.0.1:" + host.plainPort() + "/";
    }

    String plainUrl(String user) {
        return "http://" + user + ":pw@127.0.0.1:" + host.plainPort() + "/";
    }

    /** 새 빈 저장소를 만들고 설정({@code hgrc} 글)을 덧붙인 뒤 127.0.0.1 허용 환경으로 연다. */
    Hg client(String hgrc) throws Exception {
        Path dst = dir.resolve("dst" + clients++);
        TestHg.Out o = TestHg.run(dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false");
        if (o.rc() != 0) {
            throw new AssertionError(o.out());
        }
        Files.writeString(dst.resolve(".hg/hgrc"), "\n" + hgrc + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        return Hg.open(dst, OpenOptions.defaults().environment(env));
    }

    /** 정책을 줄 수 있는 판. */
    Hg client(String hgrc, AddressPolicy policy) throws Exception {
        Path dst = dir.resolve("dst" + clients++);
        TestHg.Out o = TestHg.run(dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false");
        if (o.rc() != 0) {
            throw new AssertionError(o.out());
        }
        Files.writeString(dst.resolve(".hg/hgrc"), "\n" + hgrc + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return Hg.open(dst, OpenOptions.defaults().environment(HgEnvironment.builder().addressPolicy(policy).build()));
    }

    @Override
    public void close() throws IOException {
        try {
            host.close();
        } finally {
            try {
                hg.close();
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
    }
}
