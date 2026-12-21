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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S10 B-57 와 S16 E-6(구현 시험 항목, 정답은 S16 {@code decode} 의 pushkey 사례): wire 로 받는 bookmark 이름은 E-5 로 풀어 UTF-8 로
 * 저장하고, 이름 찾기도 푼 값으로 한다. {@code n\xe9w}(ISO-8859-1 바이트)와 {@code n\xc3\xa9w}(UTF-8)는 같은 이름이다.
 */
class PushkeyWireNameTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] RAW = {'n', (byte) 0xe9, 'w'};
    private static final byte[] UTF8 = "néw".getBytes(StandardCharsets.UTF_8);

    private interface Body {
        void run(Path repo, String n0, String n1) throws Exception;
    }

    private static void with(byte[] stored, Body body) throws Exception {
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path repo = root.resolve("line");
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            String n0 = HEX.formatHex(st.revlog().node(0));
            String n1 = HEX.formatHex(st.revlog().node(1));
            Path file = repo.resolve(".hg/bookmarks");
            if (stored == null) {
                Files.deleteIfExists(file);
            } else {
                byte[] line = (n0 + " ").getBytes(StandardCharsets.US_ASCII);
                byte[] all = new byte[line.length + stored.length + 1];
                System.arraycopy(line, 0, all, 0, line.length);
                System.arraycopy(stored, 0, all, line.length, stored.length);
                all[all.length - 1] = '\n';
                Files.write(file, all);
            }
            body.run(repo, n0, n1);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static boolean pushkey(Path repo, byte[] name, String old, String neu) throws Exception {
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
        return Pushkey.bookmark(open, null, 0, true, name, old, neu);
    }

    private static byte[] file(Path repo) throws Exception {
        return Files.readAllBytes(repo.resolve(".hg/bookmarks"));
    }

    private static byte[] line(String node, byte[] name) {
        byte[] head = (node + " ").getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[head.length + name.length + 1];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(name, 0, out, head.length, name.length);
        out[out.length - 1] = '\n';
        return out;
    }

    @Test
    void 만들기는_풀어서_UTF_8_로_저장한다() throws Exception {
        with(null, (repo, n0, n1) -> {
            assertThat(pushkey(repo, RAW, "", n0)).isTrue();
            assertThat(file(repo)).isEqualTo(line(n0, UTF8));
        });
    }

    @Test
    void 저장된_UTF_8_아닌_이름을_UTF_8_키로_지우고_옮긴다() throws Exception {
        with(RAW, (repo, n0, n1) -> {
            // 지우기: 키는 UTF-8 판
            assertThat(pushkey(repo, UTF8, n0, "")).isTrue();
            assertThat(file(repo)).isEmpty();
        });
        with(RAW, (repo, n0, n1) -> {
            // 옮기기: 키는 원래 바이트, 옮기면 UTF-8 로 다시 쓰이고 같은 이름이 둘 생기지 않는다
            assertThat(pushkey(repo, RAW, n0, n1)).isTrue();
            assertThat(file(repo)).isEqualTo(line(n1, UTF8));
        });
        with(RAW, (repo, n0, n1) -> {
            // 옛 값(old)은 node 이므로 바이트 그대로 비교한다: 맞지 않으면 거절
            assertThat(pushkey(repo, UTF8, n1, "")).isFalse();
            assertThat(file(repo)).isEqualTo(line(n0, RAW));
        });
    }

    @Test
    void 없는_이름을_지우는_요청은_성공하고_아무것도_바꾸지_않는다() throws Exception {
        with(null, (repo, n0, n1) -> {
            assertThat(pushkey(repo, RAW, n0, "")).isTrue(); // 지우려는 이름이 없으면 hg 는 성공으로 답한다(S16 E-6)
            assertThat(pushkey(repo, RAW, "", "")).isTrue();
        });
    }

    // 실제 hg 7.2 관찰(2026-12-04, debugpushkey 지역 길, 파일 순서 둘과 node 배정 둘): 같은 이름이 바이트가 달리 둘(n\xe9w, néw) 저장돼 있으면
    // 파일의 뒤 줄이 이기고(바이트 형태와 상관없이), 성공한 쓰기는 하나로 합치고, 실패한 요청은 파일을 그대로 둔다.

    private static void dup(Path repo, String rawNode, String utf8Node, boolean rawFirst) throws Exception {
        byte[] a = line(rawNode, RAW);
        byte[] b = line(utf8Node, UTF8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(rawFirst ? a : b);
        out.writeBytes(rawFirst ? b : a);
        Files.write(repo.resolve(".hg/bookmarks"), out.toByteArray());
    }

    @Test
    void 같은_이름이_둘_저장돼_있으면_파일의_뒤_줄이_이긴다() throws Exception {
        for (boolean rawFirst : new boolean[] {true, false}) {
            with(null, (repo, n0, n1) -> {
                dup(repo, n0, n1, rawFirst); // 이긴 쪽: rawFirst 면 UTF-8 줄(n1), 아니면 raw 줄(n0)
                String winner = rawFirst ? n1 : n0;
                String loser = rawFirst ? n0 : n1;
                byte[] before = file(repo);
                assertThat(pushkey(repo, UTF8, loser, "")).isFalse();
                assertThat(file(repo)).isEqualTo(before);
                assertThat(pushkey(repo, UTF8, winner, "")).isTrue();
                assertThat(file(repo)).isEmpty(); // 둘 다 사라진다
            });
        }
    }

    @Test
    void 같은_이름이_둘이면_옮기면_한_줄로_합쳐진다() throws Exception {
        with(null, (repo, n0, n1) -> {
            dup(repo, n0, n1, true); // 이긴 쪽 n1
            assertThat(pushkey(repo, UTF8, n1, n0)).isTrue();
            assertThat(file(repo)).isEqualTo(line(n0, UTF8));
        });
        with(null, (repo, n0, n1) -> {
            dup(repo, n0, n1, true);
            assertThat(pushkey(repo, UTF8, n0, n1)).isTrue(); // 이긴 값과 새 값이 같으면 성공, 합치기만 한다
            assertThat(file(repo)).isEqualTo(line(n1, UTF8));
        });
    }

    @Test
    void 이름의_거절은_깨지는_것만이고_제어문자_NBSP_긴_이름은_hg_처럼_받는다() throws Exception {
        // R3b1-13: 실제 hg 7.2 의 pushkey 는 \x01, DEL, NBSP(앞뒤), 유니코드 공백, 가운데 \x0b, 5000바이트 이름을 모두 저장한다.
        // 이 서버가 거절하는 것은 빈 이름, 탭, 줄바꿈, NUL, 앞뒤 ASCII 공백뿐이다(B-57, D-3, V09 의 탭)
        byte[][] accepted = {{'a', 1, 'b'}, {'a', 0x7f, 'b'}, {(byte) 0xc2, (byte) 0xa0, 'x'}, {'x', (byte) 0xc2, (byte) 0xa0},
            {(byte) 0xe3, (byte) 0x80, (byte) 0x80, 'x'}, {'a', 0x0b, 'b'}, "n".repeat(5000).getBytes(StandardCharsets.US_ASCII)};
        for (byte[] name : accepted) {
            with(null, (repo, n0, n1) -> {
                assertThat(pushkey(repo, name, "", n0)).as(HEX.formatHex(name)).isTrue();
                assertThat(file(repo)).isEqualTo(line(n0, new String(name, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8)));
            });
        }
        byte[][] rejected = {{}, {'a', '\t', 'b'}, {'a', '\n'}, {'a', '\r'}, {'a', 0, 'b'}, {' ', 'x'}, {'x', ' '}, {0x0b, 'x'}, {'x', 0x0c}};
        for (byte[] name : rejected) {
            with(null, (repo, n0, n1) -> {
                assertThat(pushkey(repo, name, "", n0)).as("거절 " + HEX.formatHex(name)).isFalse();
                assertThat(repo.resolve(".hg/bookmarks")).doesNotExist();
            });
        }
    }

    @Test
    void 활성_bookmark_파일은_첫_줄만_이름으로_본다() throws Exception {
        // R3-27, 실제 hg 7.2 관찰: bookmarks.current 의 첫 줄(\n 이나 \r\n 앞)이 활성 이름이고 앞뒤 공백은 떼지 않는다(그러면 어느 이름과도 안 맞음)
        String[][] cases = {{"a\n", "gone"}, {"a", "gone"}, {"a\nb\n", "gone"}, {"a\r\n", "gone"}, {" a\n", "kept"}, {"a \n", "kept"},
            {"zzz\n", "kept"}, {"b\n\n", "kept"}};
        for (String[] c : cases) {
            with(null, (repo, n0, n1) -> {
                Files.writeString(repo.resolve(".hg/bookmarks"), n0 + " a\n" + n0 + " b\n");
                Files.writeString(repo.resolve(".hg/bookmarks.current"), c[0]);
                OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
                BookmarkWriter.delete(open, null, 0, java.util.List.of("a".getBytes(StandardCharsets.UTF_8)));
                assertThat(Files.exists(repo.resolve(".hg/bookmarks.current"))).as(c[0].replace("\n", "\\n").replace("\r", "\\r"))
                        .isEqualTo(c[1].equals("kept"));
            });
        }
    }

    /** B-57a: UTF-8 이 아닌 바이트열은 이름 전체를 바이트마다 한 글자로 풀어 저장한다. 길이에는 한도가 없다. */
    @Test
    void surrogateLoneAndOverlongSequencesAreDecodedByteByByteAsAWhole() throws Exception {
        String[][] cases = {
            {"61eda08062", "61c3adc2a0c28062"},
            {"c3a9ff", "c383c2a9c3bf"},
            {"61c0af62", "61c380c2af62"},
        };
        for (String[] c : cases) {
            with(null, (repo, n0, n1) -> {
                assertThat(pushkey(repo, HEX.parseHex(c[0]), "", n1)).isTrue();
                assertThat(HEX.formatHex(file(repo))).isEqualTo(HEX.formatHex((n1 + " ").getBytes(StandardCharsets.US_ASCII)) + c[1] + "0a");
            });
        }
    }

    @Test
    void aVeryLongNameIsStored() throws Exception {
        for (int length : new int[] {100_000, 1 << 20}) {
            byte[] name = "n".repeat(length).getBytes(StandardCharsets.US_ASCII);
            with(null, (repo, n0, n1) -> {
                assertThat(pushkey(repo, name, "", n1)).isTrue();
                assertThat(file(repo)).hasSize(41 + length + 1);
                RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
                assertThat(st.bookmarks()).anySatisfy(b -> assertThat(b.name()).isEqualTo(name));
            });
        }
    }
}
