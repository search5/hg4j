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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * S06 C-1: {@code server.zliblevel} 을 hg 와 같게 적용해 압축된 바이트까지 같다. 같은 저장소의 {@code getbundle}
 * 전체 응답(0.2, {@code comp=zlib})을 실제 hg 7.2 의 {@code hg serve} 와 이 서버가 보내는 바이트를 견준다(수준 1, 6, 9 에서
 * 바이트까지 같고 머리는 {@code 04 'zlib' 78 01 / 78 da}). {@code zstdlevel} 은 이 시험이 견주지 않는다: 압축된 바이트가 libzstd 판(hg 7.2 의
 * python-zstandard 와 이 서버의 1.6.0)에 따라 달라 같기를 요구하지 않는다(S06 C-1).
 */
class ZlibWireBytesVsHgTest {
    private static final String NODE = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
    private static final String QUERY = "cmd=getbundle&heads=" + NODE + "&common=" + "0".repeat(40) + "&bundlecaps=HG20%2Cbundle2%3DHG20";

    private static byte[] ours(int level) throws Exception {
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[server]\nzliblevel=" + level + "\n")) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
            Fakes.Req req = new Fakes.Req("GET", "/", QUERY.replace("%2C", ",").replace("%3D", "=")).header("X-HgProto-1", "0.1 0.2 comp=zlib");
            Fakes.Res res = new Fakes.Res();
            s.service(req.proxy(), res.proxy());
            assertThat(res.status).isEqualTo(200);
            return res.body.toByteArray();
        }
    }

    private static byte[] hgs(int level) throws Exception {
        int number;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            number = probe.getLocalPort();
        }
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC)) {
            ProcessBuilder pb = new ProcessBuilder(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\"", "/usr/bin/hg", "-R", fx.repo.toString(),
                    "serve", "-p", String.valueOf(number), "-a", "127.0.0.1", "--config", "server.zliblevel=" + level))
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            Process p = pb.start();
            try {
                // hg serve 는 출력을 파이프에 바로 내지 않으므로 포트가 열릴 때까지 되풀이해 요청한다
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (true) {
                    try {
                        HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + number + "/?" + QUERY).toURL().openConnection();
                        c.setRequestProperty("X-HgProto-1", "0.1 0.2 comp=zlib");
                        assertThat(c.getResponseCode()).isEqualTo(200);
                        return c.getInputStream().readAllBytes();
                    } catch (java.net.ConnectException notYet) {
                        assertThat(System.nanoTime()).as("hg serve 가 60초 안에 포트를 열지 않음").isLessThan(until);
                        Thread.sleep(200);
                    }
                }
            } finally {
                p.destroy();
                p.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void theZlibLevelGivesTheSameCompressedBytesAsHg() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        for (int level : new int[] {1, 6, 9}) {
            byte[] hg = hgs(level);
            byte[] mine = ours(level);
            assertThat(mine).as("수준 " + level + " 의 압축된 바이트(hg " + hg.length + ", 이 서버 " + mine.length + ")").isEqualTo(hg);
        }
    }
}
