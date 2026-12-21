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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.config.ConfigLoader;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.hooks.HookRuntime;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** How S03 hooks connect to S02 transactions and locks: hook call order, rejection cancels, and post hooks run only for changes that were applied (H-25a, H-26a, H-26b, H-27, R5-11). */
class TxnHooksIntegrationTest {
    private Path root;
    private Path store;
    private Path log;

    @BeforeEach
    void setUp() throws IOException {
        root = SafeFiles.newTempDir("txh");
        store = root.resolve(".hg/store");
        Files.createDirectories(store.resolve("data"));
        Files.writeString(root.resolve(".hg/requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        Files.writeString(store.resolve("requires"), "");
        log = root.resolve("hooklog");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(root);
    }

    private RepoLayout layout() throws IOException {
        return RepoLayout.open(root);
    }

    /** An hgrc in which every hook records its name and whether the lock files exist. The {@code reject} hook fails after recording. */
    private TxnHooks hooks(String reject) throws Exception {
        StringBuilder sb = new StringBuilder("[hooks]\n");
        for (String t : new String[] {"prewlock", "prelock", "pretxnopen", "pretxnclose", "txnclose", "txnabort"}) {
            sb.append(t).append(" = echo \"$HG_HOOKNAME w=$(test -L .hg/wlock && echo y || echo n) s=$(test -L .hg/store/lock && echo y || echo n)\" >> ")
                    .append(log).append(t.equals(reject) ? "; exit 1" : "").append('\n');
        }
        Path rc = root.resolve("hg.rc");
        Files.writeString(rc, sb.toString());
        var cfg = ConfigLoader.load(Map.of("HGRCPATH", rc.toString()), null).config();
        HookRuntime rt = new HookRuntime(root, Map.of("PATH", "/usr/bin:/bin"), null, HgHooks.builder().build());
        return new TxnHooks(new HookRunner(cfg, rt, null));
    }

    private List<String> logged() throws IOException {
        return Files.exists(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : List.of();
    }

    private static boolean exists(Path p) {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    @Test
    void 정상_닫기는_잠금_훅_다음_pretxnopen_pretxnclose_txnclose_순서이고_잠금_상태가_맞다() throws Exception {
        Transaction tx = Transaction.open(layout(), "serve", List.of(), 0, hooks(""));
        tx.append("obsstore", new byte[] {1, 2});
        tx.commit();
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n", "pretxnopen w=y s=y",
                "pretxnclose w=y s=y", "txnclose w=n s=n");
        assertThat(exists(store.resolve("obsstore"))).isTrue();
    }

    @Test
    void pretxnclose_거절은_트랜잭션을_취소해_저장소가_바뀌지_않고_txnclose_는_돌지_않는다() throws Exception {
        Transaction tx = Transaction.open(layout(), "serve", List.of(), 0, hooks("pretxnclose"));
        tx.append("obsstore", new byte[] {1, 2});
        assertThatThrownBy(tx::commit).isInstanceOfSatisfying(TxnException.class, e -> {
            assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK);
            assertThat(e.getMessage()).isEqualTo("pretxnclose hook exited with status 1");
        });
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n", "pretxnopen w=y s=y",
                "pretxnclose w=y s=y", "txnabort w=y s=y");
        assertThat(exists(store.resolve("obsstore"))).isFalse();
        assertThat(exists(store.resolve("journal"))).isFalse();
        assertThat(exists(store.resolve("undo"))).isFalse();
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
        assertThat(exists(store.resolve("lock"))).isFalse();
    }

    @Test
    void pretxnopen_거절은_아무것도_쓰지_않고_잠금을_놓는다() throws Exception {
        assertThatThrownBy(() -> Transaction.open(layout(), "serve", List.of(), 0, hooks("pretxnopen")))
                .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n", "pretxnopen w=y s=y");
        assertThat(exists(store.resolve("journal"))).isFalse();
        assertThat(exists(root.resolve(".hg/journal.desc"))).isFalse();
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
        assertThat(exists(store.resolve("lock"))).isFalse();
    }

    @Test
    void prewlock_거절은_잠금을_얻지_않고_prelock_거절은_얻은_wlock_을_놓는다() throws Exception {
        assertThatThrownBy(() -> Transaction.open(layout(), "serve", List.of(), 0, hooks("prewlock")))
                .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
        assertThat(logged()).containsExactly("prewlock w=n s=n");
        Files.delete(log);
        assertThatThrownBy(() -> Transaction.open(layout(), "serve", List.of(), 0, hooks("prelock")))
                .isInstanceOf(TxnException.class);
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n");
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
        assertThat(exists(store.resolve("lock"))).isFalse();
    }

    @Test
    void 열고_닫지_않고_중단하면_txnabort_만_돈다() throws Exception {
        Transaction tx = Transaction.open(layout(), "pull", List.of(), 0, hooks(""));
        tx.abort();
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n", "pretxnopen w=y s=y", "txnabort w=y s=y");
    }

    @Test
    void H25a_잠금_시간_초과로_거절돼도_잠금_훅은_이미_돌았고_pretxnopen_은_돌지_않는다() throws Exception {
        String other = RepoLock.selfOwner().substring(0, RepoLock.selfOwner().lastIndexOf(':')) + ":"
                + ProcessHandle.current().parent().orElseThrow().pid();
        Files.createSymbolicLink(store.resolve("lock"), Path.of(other));
        assertThatThrownBy(() -> Transaction.open(layout(), "serve", List.of(), 0, hooks("")))
                .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
        assertThat(logged()).containsExactly("prewlock w=n s=y", "prelock w=y s=y");
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
    }

    @Test
    void R5_11_되돌리다_만_저장소의_거절_A91_은_잠금_훅이_돈_뒤이고_pretxnopen_은_돌지_않는다() throws Exception {
        Files.writeString(store.resolve("rollback-incomplete"), "");
        assertThatThrownBy(() -> Transaction.open(layout(), "pull", List.of(), 0, hooks("")))
                .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ROLLBACK_INCOMPLETE));
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n");
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
    }

    @Test
    void 남은_트랜잭션_A43_거절도_잠금_훅이_돈_뒤다() throws Exception {
        Files.writeString(store.resolve("journal"), "");
        assertThatThrownBy(() -> Transaction.open(layout(), "pull", List.of(), 0, hooks("")))
                .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n");
    }

    @Test
    void H26a_recover_와_rollback_도_prewlock_prelock_을_부른다() throws Exception {
        assertThat(Recovery.recover(layout(), 0, hooks(""))).isEqualTo(Recovery.Outcome.NONE);
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n");
        Files.delete(log);
        assertThat(Rollback.rollback(layout(), 0, false, hooks("")).applied()).isFalse();
        assertThat(logged()).containsExactly("prewlock w=n s=n", "prelock w=y s=n");
        Files.delete(log);
        assertThatThrownBy(() -> Recovery.recover(layout(), 0, hooks("prelock"))).isInstanceOf(TxnException.class);
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
    }

    @Test
    void H26b_이미_쥔_잠금을_다시_얻는_곳에는_잠금_훅이_돌지_않는다() throws Exception {
        RepoLock w = RepoLock.acquire(root.resolve(".hg/wlock"), 0);
        RepoLock s = RepoLock.acquire(store.resolve("lock"), 0);
        try {
            Transaction.open(layout(), "commit", List.of(), 0, hooks("")).commit();
        } finally {
            s.close();
            w.close();
        }
        assertThat(logged()).containsExactly("pretxnopen w=y s=y", "pretxnclose w=y s=y", "txnclose w=y s=y");
        assertThat(exists(root.resolve(".hg/wlock"))).isFalse();
    }
}
