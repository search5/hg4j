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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 서버를 막 시작한 JVM 의 첫 요청이 느린 것(JVM 첫 요청 비용)을 응용이 서버 시작 때 요청 하나를 스스로 보내 줄일 수 있는지
 * 새 JVM 마다 첫 {@code branchmap} 의 시간을 재서 본다(차단 없이 값만 출력; 시간 단언은 하지 않는다). 새 JVM 을 {@code RUNS} 번씩 띄운다.
 */
@Tag("measure")
class FirstRequestWarmupMeasureTest {
    private static final int RUNS = 7;

    private static long millis(Path repo, String first) throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m", "-XX:-UsePerfData", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-cp", System.getProperty("java.class.path"), FirstRequestWarmupMeasureTest.class.getName(), repo.toString())
                .redirectErrorStream(true).start();
        try {
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line = out.readLine();
            assertThat(line).startsWith("PORT ");
            int port = Integer.parseInt(line.substring(5));
            if (first != null) {
                assertThat(RawHttp.get(port, "/?cmd=" + first).status()).isEqualTo(200);
            }
            long t0 = System.nanoTime();
            assertThat(RawHttp.get(port, "/?cmd=branchmap").status()).isEqualTo(200);
            return (System.nanoTime() - t0) / 1_000_000;
        } finally {
            p.destroyForcibly();
        }
    }

    private static long median(List<Long> v) {
        List<Long> s = new ArrayList<>(v);
        Collections.sort(s);
        return s.get(s.size() / 2);
    }

    @Test
    void measureFirstBranchmapWithAndWithoutAStartupRequest() throws Exception {
        Path root = SafeFiles.newTempDir("warmup");
        try {
            Path repo = root.resolve("r");
            try (Hg hg = Hg.init().setDirectory(repo).call()) {
                ParentSpec parent = new ParentSpec.Root();
                for (int i = 0; i < 4; i++) {
                    var n = hg.commit().setParent(parent).setUser(new HgUser("t <t@example.org>")).setMessage("x".repeat(300_000))
                            .addChange(new FileChange.Put("f" + i, FileContent.of(new byte[] {(byte) i}), null)).call();
                    parent = new ParentSpec.Node(n.node());
                }
            }
            List<Long> cold = new ArrayList<>();
            List<Long> hello = new ArrayList<>();
            List<Long> caps = new ArrayList<>();
            for (int i = 0; i < RUNS; i++) {
                cold.add(millis(repo, null));
                hello.add(millis(repo, "hello"));
                caps.add(millis(repo, "capabilities"));
            }
            System.out.println("MEASURE first branchmap median ms: cold=" + median(cold) + " afterHello=" + median(hello)
                    + " afterCapabilities=" + median(caps) + " (cold runs " + cold + ", afterHello " + hello + ")");
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** 별도 JVM: 서버를 띄워 포트를 알리고 표준 입력이 닫힐 때까지 산다. */
    public static void main(String[] args) throws Exception {
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).build();
            try (MiniContainer c = new MiniContainer(server::service)) {
                System.out.println("PORT " + c.port());
                System.out.flush();
                System.in.read();
            }
        }
    }
}
