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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * init 대상 경로의 모양(읽기 보강 R3b2-45): 중간 성분이 파일, 이름 255 바이트와 256 바이트, 쓰기 권한 없는 부모, 끝이 공백이나 점인 폴더.
 * 실제 hg 7.2 의 {@code hg init} 과 성공과 실패가 같아야 하고 실패하면 아무것도 남기지 않는다(2026-12-04 관찰).
 */
class InitDestShapesTest {
    private static boolean hgOk(Path cwd, String dest) throws Exception {
        return TestHg.run(cwd, "init", dest).rc() == 0;
    }

    private static boolean libOk(Path dest) {
        try {
            Hg.init().setDirectory(dest).call().close();
            return true;
        } catch (HgRepositoryException | io.github.search5.hg4j.errors.HgRejectedException e) {
            return false;
        }
    }

    @Test
    void 대상_모양마다_성공과_실패가_실제_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("ids");
        try {
            Path a = Files.createDirectory(work.resolve("hg"));
            Path b = Files.createDirectory(work.resolve("lib"));
            for (Path base : new Path[] {a, b}) {
                Files.createFile(base.resolve("afile"));
                Files.createDirectory(base.resolve("sp "));
                Path ro = Files.createDirectory(base.resolve("ro"));
                Files.setPosixFilePermissions(ro, PosixFilePermissions.fromString("r-x------"));
            }
            String[] dests = {"afile/b", "n".repeat(255), "n".repeat(256), "ro/x", "sp ", "dd.", "ok/nested/deeper"};
            for (String d : dests) {
                boolean hg = hgOk(a, d);
                boolean lib = libOk(b.resolve(d));
                assertThat(lib).as("대상 [%s] hg=%s", d.length() > 20 ? d.substring(0, 20) : d, hg).isEqualTo(hg);
                if (!hg) {
                    assertThat(Files.exists(b.resolve(d).resolve(".hg"))).as("실패 뒤에 .hg 가 남지 않음").isFalse();
                }
            }
            assertThatThrownBy(() -> Path.of("x\0y")).isInstanceOf(java.nio.file.InvalidPathException.class);
        } finally {
            for (String n : new String[] {"hg", "lib"}) {
                Path ro = work.resolve(n).resolve("ro");
                if (Files.exists(ro)) {
                    Files.setPosixFilePermissions(ro, PosixFilePermissions.fromString("rwx------"));
                }
            }
            SafeFiles.deleteTree(work);
        }
    }

    /** 실제 hg 7.2 는 빈 경로에 파이썬 예외로 죽는다(ValueError: rawloc must be defined; 2026-12-04 결정 266번: 거절로 맞춘다). */
    @Test
    void anEmptyDirectoryPathIsRejectedWithoutCreatingAnything() {
        assertThatThrownBy(() -> Hg.init().setDirectory(Path.of("")).call()).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(Path.of(".hg"))).isFalse();
    }
}
