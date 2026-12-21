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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.CommitCommand;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import vectors.SafeFiles;

/**
 * S14 M-8: cancellation during LFS object placement, large-file hashing, the built-in end-of-line filter, application filter
 * callbacks, and hook execution. To avoid depending on timing, the cancel signal is raised while that stage is reading its input or
 * inside the callback. A cancelled commit leaves no changelog entry, object, journal or lock behind: the {@code .hg} state stays
 * byte-identical.
 */
class CommitCancelStagesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final int SIZE = 8 << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** Content of {@code SIZE} bytes of letters with periodic newlines; sets {@code flag} once half of it has been read. */
    private static FileContent raising(AtomicBoolean flag) {
        return () -> new InputStream() {
            private int pos;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= SIZE) {
                    return -1;
                }
                int n = Math.min(Math.min(len, SIZE - pos), 8192);
                for (int i = 0; i < n; i++) {
                    b[off + i] = (byte) ((pos + i) % 61 == 60 ? '\n' : 'a' + (pos + i) % 26);
                }
                pos += n;
                if (pos >= SIZE / 2) {
                    flag.set(true);
                }
                return n;
            }
        };
    }

    private static Map<String, String> state(Path dir) throws IOException {
        Map<String, String> out = new TreeMap<>();
        Path hg = dir.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("cache") || rel.startsWith("wcache") || Files.isDirectory(p) || rel.startsWith("last-message")) {
                    continue;
                }
                out.put(rel, HexFormat.of().formatHex(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    private interface Prepare {
        CommitCommand apply(CommitCommand c, AtomicBoolean flag);
    }

    private static void cancelled(String hgrc, Prepare prepare) throws Exception {
        Path work = SafeFiles.newTempDir("cstage");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            NodeId base;
            try (Hg hg = Hg.open(dir, options())) {
                base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgeol", FileContent.of("[patterns]\n**.txt = native\n"
                                .getBytes(StandardCharsets.UTF_8)), null)).call().node();
            }
            if (!hgrc.isEmpty()) {
                Files.writeString(dir.resolve(".hg/hgrc"), hgrc);
            }
            Map<String, String> before = state(dir);
            try (Hg hg = Hg.open(dir, options())) {
                AtomicBoolean flag = new AtomicBoolean();
                CommitCommand c = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("two").setDate(WHEN)
                        .setProgressMonitor(flag::get);
                CommitCommand ready = prepare.apply(c, flag);
                assertThatThrownBy(ready::call).isInstanceOf(HgCancelledException.class);
                assertThat(flag).isTrue();
            }
            assertThat(state(dir)).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void LFS_객체를_놓는_중의_취소() throws Exception {
        cancelled("[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n",
                (c, f) -> c.addChange(new FileChange.Put("big.bin", raising(f), null)));
    }

    @Test
    void large_file_을_해시하는_중의_취소() throws Exception {
        cancelled("[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n",
                (c, f) -> c.addChange(new FileChange.Put("x.big", raising(f), null)));
    }

    @Test
    void 내장_줄_끝_필터_중의_취소() throws Exception {
        cancelled("", (c, f) -> c.setContentFilters(ContentFilters.builder().builtinEol(true).build())
                .addChange(new FileChange.Put("big.txt", raising(f), null)));
    }

    @Test
    void 응용_필터_콜백_안의_취소() throws Exception {
        cancelled("", (c, f) -> c.setContentFilters(ContentFilters.builder().add("glob:*.sql", (path, in, out) -> {
            f.set(true);
            in.transferTo(out);
        }).build()).addChange(new FileChange.Put("q.sql", raising(new AtomicBoolean()), null)));
    }

    /** A shell hook is not killed by cancellation (M-8 does not cover hooks). The cancellation check after the hook returns rolls everything back, so the outcome is either success or an unchanged repository. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void 셸_훅이_도는_중의_취소는_성공이거나_불변이다() throws Exception {
        Path work = SafeFiles.newTempDir("cstage");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            Path mark = work.resolve("mark");
            Files.writeString(dir.resolve(".hg/hgrc"), "[hooks]\npretxncommit = touch " + mark + "; sleep 3\n");
            Map<String, String> before = state(dir);
            try (Hg hg = Hg.open(dir, options())) {
                CommitCommand c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .setProgressMonitor(() -> Files.exists(mark))
                        .addChange(new FileChange.Put("a", FileContent.of(new byte[] {'a'}), null));
                try {
                    c.call();
                    assertThat(hg.verify().call().changesets()).isEqualTo(1);
                } catch (HgCancelledException e) {
                    assertThat(state(dir)).isEqualTo(before);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Cancellation raised inside a Java pre-commit hook: the outcome is either success or an unchanged repository (M-8). */
    @Test
    void Java_훅_안에서_올린_취소는_성공이거나_불변이다() throws Exception {
        Path work = SafeFiles.newTempDir("cstage");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            Map<String, String> before = state(dir);
            try (Hg hg = Hg.open(dir, options())) {
                AtomicBoolean flag = new AtomicBoolean();
                CommitCommand c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .setProgressMonitor(flag::get).setHooks(HgHooks.builder().onPreCommitChangeset(x -> {
                            flag.set(true);
                            return true;
                        }).build()).addChange(new FileChange.Put("a", FileContent.of(new byte[] {'a'}), null));
                try {
                    c.call();
                    assertThat(hg.verify().call().changesets()).isEqualTo(1);
                } catch (HgCancelledException e) {
                    assertThat(state(dir)).isEqualTo(before);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
