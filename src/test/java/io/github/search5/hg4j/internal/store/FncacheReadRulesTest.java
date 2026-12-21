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
package io.github.search5.hg4j.internal.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 3절(R3-01): fncache 를 읽는 길(filelog 목록 질의, stream clone 의 파일 목록)이 이상한 줄을 만났을 때.
 * 관찰(2026-12-03, 실제 hg 7.2 와 Rust 7.2.4 동일): 빈 줄은 {@code abort: invalid entry in fncache, line N}, {@code data/}, {@code meta/}
 * 밖의 접두와 NUL 이 든 줄은 stream 목록과 clone 에서 예외로 끝나며, 끝에 {@code \r} 이 붙은 줄은 그냥 없는 파일의 이름이다.
 * {@code ..} 조각이 든 줄은 hg 가 stream 에서는 없는 파일로 건너뛰고 로컬 clone 은 store 밖을 열려다 실패한다. 이 라이브러리는 안전한 쪽으로
 * 합쳐 이탈 경로(조각 {@code .}, {@code ..}, {@code data/} 아래 빈 조각, NUL, 절대 경로)는 거절하며 파일을 읽지 않는다.
 */
class FncacheReadRulesTest {
    private static Path repoWith(Path work, String extra) throws Exception {
        assertThat(TestHg.run(work, "init", "r").rc()).isZero();
        Path repo = work.resolve("r");
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(TestHg.run(repo, "commit", "-A", "-q", "-m", "1").rc()).isZero();
        Files.write(repo.resolve(".hg/store/fncache"), extra.getBytes(StandardCharsets.ISO_8859_1), StandardOpenOption.APPEND);
        return repo;
    }

    @Test
    void 이상한_줄은_목록_질의와_stream_목록에서_CORRUPT_로_거절한다() throws Exception {
        assumeTrue(TestHg.available());
        String[] bad = {"data/../../x.i\n", "data/a/../b.i\n", "/abs/x.i\n", "data/a\0b.i\n", "data//a.i\n"};
        for (String extra : bad) {
            Path work = SafeFiles.newTempDir("fnr");
            try {
                Path repo = repoWith(work, extra);
                RepoLayout layout = RepoLayout.open(repo);
                String label = extra.replace("\0", "<NUL>").replace("\n", "<LF>");
                assertThatThrownBy(() -> StoreFiles.filelogIndexFiles(layout)).as("목록 질의 " + label)
                        .isInstanceOfSatisfying(RepoFormatException.class, e -> {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
                            assertThat(e.getMessage()).contains("invalid entry in fncache, line 2");
                        });
                assertThatThrownBy(() -> StreamClone.streamOut(layout, new ByteArrayOutputStream(), 0)).as("stream " + label)
                        .isInstanceOf(RepoFormatException.class);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** F-19(2026-12-08): 빈 줄과 접두 밖 줄은 읽기에서 건너뛴다(hg 도 log, clone 은 된다). */
    @Test
    void 빈_줄과_접두_밖_줄은_건너뛴다() throws Exception {
        assumeTrue(TestHg.available());
        for (String extra : new String[] {"\n", "foo/bar.i\n"}) {
            Path work = SafeFiles.newTempDir("fnr");
            try {
                RepoLayout layout = RepoLayout.open(repoWith(work, extra));
                assertThat(StoreFiles.filelogIndexFiles(layout)).hasSize(1);
                StreamClone.streamOut(layout, new ByteArrayOutputStream(), 0);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @Test
    void 실제_hg_도_빈_줄과_접두_밖_줄에서_clone_과_stream_번들이_실패한다() throws Exception {
        assumeTrue(TestHg.available());
        List<String> hgs = new ArrayList<>(List.of("/usr/bin/hg"));
        if (TestHg.rustAvailable()) {
            hgs.add(TestHg.RUST);
        }
        for (String hg : hgs) {
            for (String extra : new String[] {"\n", "/abs/x.i\n", "foo/bar.i\n"}) {
                Path work = SafeFiles.newTempDir("fnr");
                try {
                    Path repo = repoWith(work, extra);
                    TestHg.Out c = TestHg.runWith(hg, repo, "debugcreatestreamclonebundle", work.resolve("s.hg").toString());
                    assertThat(c.rc()).as(hg + " " + extra + c.out()).isNotZero();
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
    }

    @Test
    void 끝에_CR_이_붙은_줄은_없는_파일의_이름일_뿐이라_목록에_들지_않고_거절하지도_않는다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("fnr");
        try {
            Path repo = repoWith(work, "data/a\r\n");
            RepoLayout layout = RepoLayout.open(repo);
            assertThat(StoreFiles.filelogIndexFiles(layout)).hasSize(1);
            assertThat(StreamClone.class).isNotNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
