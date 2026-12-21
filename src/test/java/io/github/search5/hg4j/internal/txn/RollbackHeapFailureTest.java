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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 L-1, 255번 후속: 되돌리는 도중 힙 부족이 다시 나도 저장소는 온전하거나 recover 로 온전해진다(주입 시험). */
class RollbackHeapFailureTest {
    private final List<Path> roots = new ArrayList<>();

    @AfterEach
    void tearDown() throws IOException {
        TxnApply.probe = () -> { };
        for (Path r : roots) {
            SafeFiles.deleteTree(r);
        }
    }

    private Path repo() throws IOException {
        Path root = SafeFiles.newTempDir("oom-");
        roots.add(root);
        Path store = root.resolve(".hg/store");
        Files.createDirectories(store.resolve("data"));
        Files.writeString(root.resolve(".hg/requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        Files.writeString(store.resolve("requires"), "");
        Files.writeString(store.resolve("obsstore"), "before-obs");
        Files.writeString(store.resolve("00manifest.i"), "before-changelog");
        Files.writeString(store.resolve("phaseroots"), "before-phase");
        return root;
    }

    /** 덧붙이기 둘, 사본 복원 하나, 새 파일 하나를 가진 트랜잭션. */
    private static Transaction change(Path root) throws IOException {
        Transaction tx = Transaction.open(RepoLayout.open(root), "commit", List.of(), 0);
        Path store = root.resolve(".hg/store");
        tx.append("00manifest.i", "-added".getBytes(StandardCharsets.US_ASCII));
        tx.append("obsstore", "-added".getBytes(StandardCharsets.US_ASCII));
        tx.append("data/new.i", "new".getBytes(StandardCharsets.US_ASCII));
        tx.backup(TxnPaths.STORE, "phaseroots");
        // 사본은 하드 링크일 수 있으므로 제품처럼 새 파일로 바꿔 끼운다
        Path next = Files.writeString(store.resolve("phaseroots.next"), "changed");
        Files.move(next, store.resolve("phaseroots"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return tx;
    }

    private static Map<String, String> store(Path root) throws IOException {
        Map<String, String> m = new java.util.TreeMap<>();
        for (String n : new String[] {"00manifest.i", "obsstore", "phaseroots", "data/new.i", "journal"}) {
            Path p = root.resolve(".hg/store").resolve(n);
            m.put(n, Files.exists(p) ? Files.readString(p) : "(없음)");
        }
        return m;
    }

    private static final Map<String, String> ORIGINAL = Map.of("00manifest.i", "before-changelog", "obsstore", "before-obs",
            "phaseroots", "before-phase", "data/new.i", "(없음)", "journal", "(없음)");

    @Test
    void 중단_콜백이_힙_부족을_던져도_되돌리고_그_오류를_알린다() throws Exception {
        Path root = repo();
        Transaction tx = change(root);
        tx.onAbort(t -> {
            throw new OutOfMemoryError("injected");
        });
        assertThatThrownBy(tx::abort).isInstanceOf(OutOfMemoryError.class);
        assertThat(store(root)).containsExactlyInAnyOrderEntriesOf(ORIGINAL);
        Transaction.open(RepoLayout.open(root), "next", List.of(), 0).close();
    }

    @Test
    void 되돌리기의_어느_단계에서_힙_부족이_나도_recover_로_온전해진다() throws Exception {
        int steps = 0;
        for (int failAt = 0; failAt < 50; failAt++) {
            Path root = repo();
            Transaction tx = change(root);
            AtomicInteger at = new AtomicInteger();
            int target = failAt;
            TxnApply.probe = () -> {
                if (at.getAndIncrement() == target) {
                    throw new OutOfMemoryError("injected");
                }
            };
            Throwable thrown = null;
            try {
                tx.abort();
            } catch (OutOfMemoryError e) {
                thrown = e;
            }
            TxnApply.probe = () -> { };
            if (thrown == null) {
                assertThat(store(root)).containsExactlyInAnyOrderEntriesOf(ORIGINAL);
                break;
            }
            steps++;
            if (Files.exists(root.resolve(".hg/store/journal"))) {
                Recovery.recover(RepoLayout.open(root), 0);
            }
            assertThat(store(root)).as("단계 %d", failAt).containsExactlyInAnyOrderEntriesOf(ORIGINAL);
            Transaction.open(RepoLayout.open(root), "next", List.of(), 0).close();
        }
        assertThat(steps).isGreaterThanOrEqualTo(6);
    }

    private static void injectAt(int target) {
        AtomicInteger at = new AtomicInteger();
        TxnApply.probe = () -> {
            if (at.getAndIncrement() == target) {
                throw new OutOfMemoryError("injected");
            }
        };
    }

    /** 8205: recover 중에 다시 힙 부족이 나도 다음 recover 가 온전하게 만든다. */
    @Test
    void recover_중의_두_번째_힙_부족_뒤에도_다음_recover_로_온전해진다() throws Exception {
        int steps = 0;
        for (int failAt = 0; failAt < 50; failAt++) {
            Path root = repo();
            Transaction tx = change(root);
            injectAt(0);
            assertThatThrownBy(tx::abort).isInstanceOf(OutOfMemoryError.class);
            assertThat(root.resolve(".hg/store/journal")).exists();
            injectAt(failAt);
            boolean failed = false;
            try {
                Recovery.recover(RepoLayout.open(root), 0);
            } catch (OutOfMemoryError e) {
                failed = true;
            }
            TxnApply.probe = () -> { };
            if (!failed) {
                break;
            }
            steps++;
            if (Files.exists(root.resolve(".hg/store/journal"))) {
                Recovery.recover(RepoLayout.open(root), 0);
            }
            assertThat(store(root)).as("단계 %d", failAt).containsExactlyInAnyOrderEntriesOf(ORIGINAL);
        }
        assertThat(steps).isGreaterThanOrEqualTo(6);
    }

    /** 8205: journal 을 읽지 못하면 recover 는 실패하고 아무것도 바꾸지 않으며, 읽을 수 있게 되면 온전해진다. */
    @Test
    void journal_을_읽지_못하는_recover_는_저장소를_바꾸지_않는다() throws Exception {
        Path root = repo();
        Transaction tx = change(root);
        injectAt(0);
        assertThatThrownBy(tx::abort).isInstanceOf(OutOfMemoryError.class);
        TxnApply.probe = () -> { };
        Path journal = root.resolve(".hg/store/journal");
        var mode = Files.getPosixFilePermissions(journal);
        Map<String, String> before = new java.util.TreeMap<>(store(root));
        Files.setPosixFilePermissions(journal, java.util.Set.of());
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(journal), "root 는 권한을 무시한다");
        assertThatThrownBy(() -> Recovery.recover(RepoLayout.open(root), 0)).isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(journal, mode);
        assertThat(store(root)).isEqualTo(before);
        Recovery.recover(RepoLayout.open(root), 0);
        assertThat(store(root)).containsExactlyInAnyOrderEntriesOf(ORIGINAL);
    }

    /** 8205: 게시(commit) 도중의 힙 부족. 저장소는 트랜잭션 전이거나 recover 로 트랜잭션 전이 된다. */
    @Test
    void 게시_도중의_힙_부족_뒤에는_트랜잭션_전_상태가_된다() throws Exception {
        Path root = repo();
        Transaction tx = change(root);
        tx.addPublication(Transaction.ORDER_CHANGELOG, () -> {
            throw new OutOfMemoryError("injected");
        }, null);
        assertThatThrownBy(tx::commit).isInstanceOf(OutOfMemoryError.class);
        tx.close();
        if (Files.exists(root.resolve(".hg/store/journal"))) {
            Recovery.recover(RepoLayout.open(root), 0);
        }
        assertThat(store(root)).containsExactlyInAnyOrderEntriesOf(ORIGINAL);
        Transaction.open(RepoLayout.open(root), "next", List.of(), 0).close();
    }
}
