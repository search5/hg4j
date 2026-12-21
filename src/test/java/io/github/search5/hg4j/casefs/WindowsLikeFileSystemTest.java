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
package io.github.search5.hg4j.casefs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.common.FileLinks;
import io.github.search5.hg4j.internal.common.WindowsNames;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Behavior on a file system that cannot use symbolic links, POSIX permissions or link counts, as on Windows. With no Windows
 * available, it is imitated with the JDK zip file system, which supports none of these. The Windows naming rules are checked through
 * the predicate function.
 */
class WindowsLikeFileSystemTest {
    private interface InZip {
        void run(Path root) throws Exception;
    }

    private static void inZip(InZip body) throws Exception {
        Path work = SafeFiles.newTempDir("winlike");
        try (FileSystem fs = FileSystems.newFileSystem(URI.create("jar:" + work.resolve("fs.zip").toUri()), Map.of("create", "true"))) {
            body.run(fs.getPath("/"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 심볼릭_링크를_만들_수_없으면_일반_파일_잠금을_쓴다() throws Exception {
        inZip(root -> {
            Path lock = root.resolve("lock");
            try (RepoLock held = RepoLock.acquire(lock, 0)) {
                assertThat(held).isNotNull();
                assertThat(Files.readString(lock)).isEqualTo(RepoLock.selfOwner());
                Thread other = new Thread(() -> assertThatThrownBy(() -> RepoLock.acquire(lock, 0)).isInstanceOf(TxnException.class));
                other.start();
                other.join();
            }
            assertThat(lock).doesNotExist();
        });
    }

    @Test
    void 링크_수를_알_수_없으면_다른_이름이_있다고_보고_덧붙이기_전에_복사한다() throws Exception {
        inZip(root -> {
            Path f = root.resolve("00manifest.i");
            Files.writeString(f, "x");
            assertThat(FileLinks.isShared(f)).isTrue();
        });
    }

    @Test
    void files_보관은_POSIX_권한이_없는_파일_시스템에도_쓴다() throws Exception {
        Path work = SafeFiles.newTempDir("winlike");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).call()) {
            var node = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@example.org>")).setMessage("m")
                    .addChange(new FileChange.Put("d/a", FileContent.of("1\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            inZip(root -> {
                Path out = root.resolve("out");
                hg.archive().setRevision(node).setFormat(ArchiveFormat.FILES).setDestination(out).setMeta(false).call();
                assertThat(Files.readString(out.resolve("d/a"))).isEqualTo("1\n");
            });
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void Windows_에서_다른_것이_되는_이름을_알아본다() {
        for (String bad : List.of("a\\b", "..\\..\\x", "c:x", "a:stream", "x.", "x ", "CON", "con.txt", "Aux", "nul.tar.gz", "COM1",
                "lpt9.log", "a<b", "a>b", "a\"b", "a|b", "a?b", "a*b", "a\u0001b")) {
            assertThat(WindowsNames.safe(bad)).as(bad).isFalse();
        }
        for (String good : List.of("a", ".hgtags", "console", "com10", "aux_", "x.y", "café", "-x", "nulls")) {
            assertThat(WindowsNames.safe(good)).as(good).isTrue();
        }
    }
}
