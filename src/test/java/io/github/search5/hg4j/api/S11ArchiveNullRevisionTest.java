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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S11 2절 기본값 문장, 3.1 끝 문장(읽기 보강 R3b3-25, 모순 후보 C4): 개정을 정하지 않았거나 영 node(null)로 푸는 archive 는 실제 hg 처럼
 * {@code no working directory: please specify a revision}(USAGE)로 거절하고 목적지에 아무것도 남기지 않는다(hg 7.2 에서 {@code -r null},
 * 작업 사본 부모가 null 일 때 모두 같은 abort 였다: tar, tgz, zip, files).
 */
class S11ArchiveNullRevisionTest {
    @Test
    void archiveOfTheNullRevisionIsRefusedAndLeavesNothing() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("anull");
        try (Hg hg = Hg.open(root.resolve("basic"))) {
            for (ArchiveFormat f : new ArchiveFormat[] {ArchiveFormat.TAR, ArchiveFormat.TGZ, ArchiveFormat.ZIP, ArchiveFormat.FILES}) {
                Path out = work.resolve("o-" + f.name());
                for (RevisionSelector sel : new RevisionSelector[] {new RevisionSelector.NullRevision(), new RevisionSelector.Any("null"),
                    new RevisionSelector.WorkingParent(), null}) {
                    assertThatThrownBy(() -> {
                        ArchiveCommand c = hg.archive().setFormat(f).setDestination(out);
                        if (sel != null) {
                            c.setRevision(sel);
                        }
                        c.call();
                    }).isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
                    assertThat(out).doesNotExist();
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
        }
    }
}
