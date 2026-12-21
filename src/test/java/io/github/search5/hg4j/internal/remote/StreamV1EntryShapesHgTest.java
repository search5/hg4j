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

import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3-14 의 남은 부분(S04 10.4, E-51): v1 stream(stream_out 모양)에서 디렉터리 성분의 {@code.hg}
 * 덧붙임을 뗀 뒤 이름이 겹치는 경우와 대소문자만 다른 이름. 실제 hg 7.2 는 {@code hg debugapplystreamclonebundle} 로 v1 파일
 * ({@code HGS1UN})을 빈 저장소에 적용해 관찰하고(표준판과 Rust 판), 같은 항목을 우리 {@code StreamStage.receiveV1} 에 준다.
 * 관찰: hg 는 저장소 안 파일 이름을 저장소 인코딩(대문자는 {@code _소문자}, 디렉터리 성분의 {@code .i} 와 {@code .d} 는
 * {@code .hg} 덧붙임)으로 써서 대소문자만 다른 이름도 서로 다른 파일이 되므로 대소문자 무시 파일 시스템에서도 겹치지 않는다. 대소문자
 * 무시 파일 시스템은 이 환경에 없어 직접 관찰하지 못했다(우리도 같은 인코딩으로 쓴다: 설치 경로 {@code StreamInstall}).
 */
class StreamV1EntryShapesHgTest {
    private static final String REQ = "generaldelta,revlog-compression-zstd,revlogv1,sparserevlog";

    private record Entry(String name, String data) {}

    private static Entry e(String name) {
        return new Entry(name, "AAAA");
    }

    private static Map<String, List<Entry>> cases() {
        Map<String, List<Entry>> m = new LinkedHashMap<>();
        m.put("ok-single", List.of(e("data/a.i")));
        m.put("dir-suffix-i", List.of(e("data/a.i.hg/b.i")));
        m.put("dir-suffix-d", List.of(e("data/a.d.hg/b.i")));
        m.put("dir-suffix-hg", List.of(e("data/a.hg.hg/b.i")));
        m.put("decoded-collision", List.of(e("data/a.i.hg/b.i"), e("data/a.i/b.i")));
        m.put("decoded-collision-reversed", List.of(e("data/a.i/b.i"), e("data/a.i.hg/b.i")));
        m.put("file-and-dir-same-stem", List.of(e("data/a.i"), e("data/a.i/b.i")));
        m.put("dir-and-file-same-stem", List.of(e("data/a.i/b.i"), e("data/a.i")));
        m.put("case-only-names", List.of(e("data/A.i"), e("data/a.i")));
        m.put("case-only-encoded-vs-literal", List.of(e("data/_a.i"), e("data/A.i")));
        m.put("case-only-dirs", List.of(e("data/D/x.i"), e("data/d/x.i")));
        m.put("filename-hg-suffix", List.of(e("data/a.i.hg")));
        m.put("dir-hg-suffix-on-plain-dir", List.of(e("data/dir.hg/x.i")));
        m.put("duplicate-exact", List.of(e("data/a.i"), e("data/a.i")));
        m.put("empty-data-dir-stem", List.of(e("data/.i")));
        m.put("traversal", List.of(e("data/../../esc.i")));
        m.put("absolute", List.of(e("/abs.i")));
        m.put("nul-in-name-part", List.of(e("data/a\0b.i")));
        return m;
    }

    /** 우리가 hg 보다 엄격하거나 다르게 가기로 한 모양과 이유. */
    private static final Map<String, String> STRICTER = Map.of(
            "decoded-collision", "hg 는 .hg 를 뗀 뒤 같아진 이름을 덮어쓰며 받음: 앞 내용이 사라지므로 거절(E-11 과 같은 이유)",
            "decoded-collision-reversed", "hg 는 .hg 를 뗀 뒤 같아진 이름을 덮어쓰며 받음: 앞 내용이 사라지므로 거절",
            "duplicate-exact", "hg 는 같은 이름을 덮어쓰며 받음: 거절",
            "traversal", "hg 는 .. 조각이 든 이름도 받는 판이 있음: 저장소 밖 쓰기 금지",
            "absolute", "hg 는 절대 경로 이름도 받는 판이 있음: 저장소 밖 쓰기 금지",
            "filename-hg-suffix", "hg 는 .hg 로 끝나는 파일 이름도 씀(두 판): revlog 파일 이름이 아닌 항목은 거절(S04 10.4 의 허용 이름)",
            "empty-data-dir-stem", "hg 는 data/.i 도 씀(두 판): 줄기가 빈 이름은 revlog 파일이 아니라 거절",
            "nul-in-name-part", "hg 의 반응이 판마다 다름: 이름의 NUL 은 거절");

    private static byte[] hgFile(List<Entry> es) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Entry x : es) {
            body.writeBytes(x.name().getBytes(StandardCharsets.ISO_8859_1));
            body.write(0);
            body.writeBytes(Integer.toString(x.data().length()).getBytes(StandardCharsets.US_ASCII));
            body.write('\n');
            body.writeBytes(x.data().getBytes(StandardCharsets.ISO_8859_1));
        }
        byte[] req = (REQ + "\0").getBytes(StandardCharsets.US_ASCII);
        ByteBuffer h = ByteBuffer.allocate(6 + 8 + 8 + 2 + req.length);
        h.put("HGS1UN".getBytes(StandardCharsets.US_ASCII)).putLong(es.size()).putLong(body.size()).putShort((short) req.length).put(req);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(h.array());
        o.writeBytes(body.toByteArray());
        return o.toByteArray();
    }

    private static byte[] wire(List<Entry> es) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        long total = 0;
        for (Entry x : es) {
            body.writeBytes(x.name().getBytes(StandardCharsets.ISO_8859_1));
            body.write(0);
            body.writeBytes(Integer.toString(x.data().length()).getBytes(StandardCharsets.US_ASCII));
            body.write('\n');
            body.writeBytes(x.data().getBytes(StandardCharsets.ISO_8859_1));
            total += x.data().length();
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(("0\n" + es.size() + " " + total + "\n").getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(body.toByteArray());
        return o.toByteArray();
    }

    private static boolean hgAccepts(String bin, Path dir, String name, List<Entry> es) throws Exception {
        Path dest = dir.resolve("h-" + name);
        assertThat(TestHg.runWith(bin, dir, "init", dest.toString()).rc()).isZero();
        Path f = dir.resolve("b-" + name + ".hg");
        Files.write(f, hgFile(es));
        return TestHg.runWith(bin, dir, "-R", dest.toString(), "debugapplystreamclonebundle", f.toString()).rc() == 0;
    }

    private static boolean oursAccepts(Path dir, String name, List<Entry> es) {
        try (Watchdog wd = new Watchdog(0, 0, () -> false);
                StreamStage st = StreamStage.receiveV1(dir.resolve("o-" + name), new ByteArrayInputStream(wire(es)),
                        Set.of("generaldelta", "revlog-compression-zstd", "revlogv1", "sparserevlog"), wd)) {
            return st != null;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void v1EntryShapesAreHandledLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("streamv1-");
        try {
            StringBuilder diffs = new StringBuilder();
            List<String> bins = TestHg.rustAvailable() ? List.of("/usr/bin/hg", TestHg.RUST) : List.of("/usr/bin/hg");
            for (Map.Entry<String, List<Entry>> c : cases().entrySet()) {
                boolean o = oursAccepts(dir, c.getKey(), c.getValue());
                for (String bin : bins) {
                    boolean h = hgAccepts(bin, dir, c.getKey() + (bin.equals("/usr/bin/hg") ? "-std" : "-rust"), c.getValue());
                    if (STRICTER.containsKey(c.getKey())) {
                        // 우리가 거절하는 것이 기본: hg 가 받든 말든 우리는 거절
                        assertThat(o).as(c.getKey() + " (의도한 차이: " + STRICTER.get(c.getKey()) + ")").isFalse();
                    } else if (o != h) {
                        diffs.append(c.getKey()).append(' ').append(bin).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                    }
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
