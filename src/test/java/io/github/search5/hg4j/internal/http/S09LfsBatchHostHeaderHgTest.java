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

import io.github.search5.hg4j.api.RemoteFixtures;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * LFS batch 응답의 {@code href} 는 요청의 {@code Host} 헤더로 만들고 {@code X-Forwarded-Host},
 * {@code X-Forwarded-Proto} 는 무시한다(S09 14절 2번 항목: "요청의 scheme, {@code Host} 만 본다"). 실제 hg 7.2 의 {@code hg serve} 와
 * 이 라이브러리 서버에 같은 요청(Host 를 {@code evil.example:99} 로 덮고 X-Forwarded 두 헤더를 붙임)을 보내 {@code href} 를 견준다.
 * 두 서버의 포트가 다르므로 {@code Host} 는 같은 값을 직접 지정해 보낸다.
 */
@Tag("serial")
class S09LfsBatchHostHeaderHgTest {
    private static final String BATCH = "/.git/info/lfs/objects/batch";
    private static final byte[] A = "hello lfs text file\n".getBytes(StandardCharsets.UTF_8);
    private static final Pattern HREF = Pattern.compile("\"href\"\\s*:\\s*\"([^\"]+)\"");

    /** Host 를 지정해 batch 를 보내고 응답 본문의 첫 href 를 돌려준다(없으면 응답 전체). */
    private static String href(int port, String host, boolean forwarded) throws IOException {
        String body = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + S09Support.oid(A) + "\",\"size\":" + A.length + "}]}";
        StringBuilder sb = new StringBuilder("POST ").append(BATCH).append(" HTTP/1.1\r\nHost: ").append(host).append("\r\n");
        if (forwarded) {
            sb.append("X-Forwarded-Host: fwd.example\r\nX-Forwarded-Proto: https\r\n");
        }
        sb.append("Accept: application/vnd.git-lfs+json\r\nContent-Type: application/vnd.git-lfs+json\r\nContent-Length: ")
                .append(body.length()).append("\r\nConnection: close\r\n\r\n").append(body);
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(60000);
            s.getOutputStream().write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            RawHttp.Response r = RawHttp.parse(s.getInputStream().readAllBytes());
            assertThat(r.status()).isEqualTo(200);
            Matcher m = HREF.matcher(r.text());
            assertThat(m.find()).as(r.text()).isTrue();
            return m.group(1);
        }
    }

    @Test
    void hrefFollowsTheHostHeaderAndIgnoresXForwarded() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        String oid = S09Support.oid(A);
        String expected = "http://evil.example:99/.hg/lfs/objects/" + oid;
        String hgHref;
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            try (RemoteFixtures.HgServe s = new RemoteFixtures.HgServe(fx.work, fx.repo, List.of())) {
                hgHref = href(s.port, "evil.example:99", true);
                // X-Forwarded 가 없어도 같다(Host 만 본다)
                assertThat(href(s.port, "evil.example:99", false)).isEqualTo(hgHref);
            }
            assertThat(hgHref).as("hg 7.2 관찰값").isEqualTo(expected);
            assertThat(href(fx.port(), "evil.example:99", true)).as("이 라이브러리 서버").isEqualTo(hgHref);
            assertThat(href(fx.port(), "evil.example:99", false)).isEqualTo(hgHref);
        }
    }
}
