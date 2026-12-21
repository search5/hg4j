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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S14 C-46a (5): a {@code .hgeol} larger than 8 MiB is rejected as CONFIG and the repository stays unchanged; exactly 8 MiB is accepted. */
class S14HgeolLimitTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final int LIMIT = 8 << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static byte[] hgeolOf(int size) {
        byte[] b = new byte[size];
        Arrays.fill(b, (byte) ' ');
        byte[] head = "[patterns]\n**.txt = native\n# ".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(head, 0, b, 0, head.length);
        b[size - 1] = '\n';
        return b;
    }

    private static boolean empty(Hg hg) throws Exception {
        return hg.tip().call().isZero();
    }

    @Test
    void S14_C_46a_5_hgeol_이_8_MiB_를_넘으면_CONFIG_로_거절하고_정확히_8_MiB_는_받는다() throws Exception {
        Path work = SafeFiles.newTempDir("hgeollimit");
        try {
            Path dir = work.resolve("r");
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
                var over = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big").setDate(WHEN).setContentFilters(eol)
                        .addChange(new FileChange.Put(".hgeol", FileContent.of(hgeolOf(LIMIT + 1)), null))
                        .addChange(new FileChange.Put("a.txt", FileContent.of("a\r\n".getBytes(StandardCharsets.US_ASCII)), null));
                assertThatThrownBy(over::call).isInstanceOfSatisfying(HgException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
                assertThat(empty(hg)).as("거절된 커밋은 저장소를 바꾸지 않는다").isTrue();
                var exact = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("ok").setDate(WHEN).setContentFilters(eol)
                        .addChange(new FileChange.Put(".hgeol", FileContent.of(hgeolOf(LIMIT)), null))
                        .addChange(new FileChange.Put("a.txt", FileContent.of("a\r\n".getBytes(StandardCharsets.US_ASCII)), null));
                assertThat(exact.call().node()).isNotNull();
                assertThat(empty(hg)).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
