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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.format.ExtraEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** {@code Stager}: the header rule for stored file-revision text (S01 F-35), and spilling content larger than 4 MiB to a temporary file (S14 M-1). */
class StagerTest {
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void 머리는_복사_정보가_있거나_내용이_표지로_시작할_때만_붙는다() throws Exception {
        Path dir = SafeFiles.newTempDir("st");
        try {
            Stager plain = new Stager(dir, List.of());
            plain.write(b("hello"));
            var p = plain.finish();
            assertThat(p.mem()).isEqualTo(b("hello"));
            assertThat(p.headerLen()).isZero();

            Stager marked = new Stager(dir, List.of());
            marked.write(b("\u0001\nbody"));
            var m = marked.finish();
            assertThat(m.mem()).isEqualTo(b("\u0001\n\u0001\n\u0001\nbody"));
            assertThat(m.headerLen()).isEqualTo(4);

            Stager copy = new Stager(dir, List.of(new ExtraEntry(b("copy"), b("a")), new ExtraEntry(b("copyrev"), b("0".repeat(40)))));
            copy.write(b("x"));
            var c = copy.finish();
            assertThat(new String(c.mem(), StandardCharsets.ISO_8859_1)).isEqualTo("\u0001\ncopy: a\ncopyrev: " + "0".repeat(40) + "\n\u0001\nx");

            Stager tiny = new Stager(dir, List.of());
            tiny.write(b("\u0001"));
            assertThat(tiny.finish().mem()).isEqualTo(b("\u0001"));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 메모리_한도를_넘으면_임시_파일로_흘리고_지울_수_있다() throws Exception {
        Path dir = SafeFiles.newTempDir("st");
        try {
            Stager s = new Stager(dir, List.of());
            byte[] chunk = new byte[1 << 20];
            for (int i = 0; i < 6; i++) {
                s.write(chunk);
            }
            var sd = s.finish();
            assertThat(sd.mem()).isNull();
            assertThat(sd.length()).isEqualTo(6L << 20);
            assertThat(Files.size(sd.file())).isEqualTo(6L << 20);
            sd.delete();
            assertThat(Files.exists(sd.file())).isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
