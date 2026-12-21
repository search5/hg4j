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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.hooks.CommitContext;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Rollback;
import io.github.search5.hg4j.model.SignResult;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Public S12 API for creating signatures: {@code hg.sign()} (signer callback, prebuilt signatures, local signatures, concurrency, hooks, rollback). */
class S12PublicSignApiTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String PARENT = "7dff41e292acfb2f75a060d8fdb6c61ca9d9897b";
    private static final String TARGET = "ff96a10a0e79c4cd30e34b081d023e90758c3511";

    private static Map<?, ?> vector(String id) throws Exception {
        for (Object o : (List<?>) Vectors.json("S12", "sign.json.xz")) {
            if (id.equals(((Map<?, ?>) o).get("id"))) {
                return (Map<?, ?>) o;
            }
        }
        throw new IllegalStateException(id);
    }

    private static byte[] sig(Map<?, ?> v, int i) {
        return Base64.getDecoder().decode((String) ((List<?>) v.get("sigs")).get(i));
    }

    private interface Body {
        void run(Path repo, Hg hg, Map<?, ?> v) throws Exception;
    }

    private static void with(String id, Body body) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Map<?, ?> v = vector(id);
        Path root = Vectors.bundle("S12", "repos.tar.xz").freshCopy((String) v.get("repo"));
        try (Hg hg = Hg.open(root.resolve((String) v.get("repo")))) {
            body.run(root.resolve((String) v.get("repo")), hg, v);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static SignCommand base(Hg hg, Map<?, ?> v) {
        return hg.sign().setParent(new ParentSpec.Node(NodeId.fromHex((String) v.get("parent"))))
                .setUser(new HgUser((String) v.get("user")))
                .setDate(OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(((Number) v.get("time")).longValue()),
                        ZoneOffset.ofTotalSeconds(-((Number) v.get("tz")).intValue())));
    }

    private static List<NodeId> targets(Map<?, ?> v) {
        List<NodeId> out = new ArrayList<>();
        for (Object t : (List<?>) v.get("targets")) {
            out.add(NodeId.fromHex((String) t));
        }
        return out;
    }

    @Test
    void signerIsCalledPerTargetInOrderWithoutLocksAndNodeMatchesHg() throws Exception {
        with("multi", (repo, hg, v) -> {
            List<String> seen = new ArrayList<>();
            SignResult r = base(hg, v).setTargets(targets(v)).setSigner(text -> {
                assertThat(text).hasSize(41);
                seen.add(new String(text, StandardCharsets.US_ASCII).trim());
                assertThat(Files.exists(repo.resolve(".hg/wlock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
                assertThat(Files.exists(repo.resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
                return sig(v, seen.size() - 1);
            }).call();
            assertThat(seen).containsExactly((String) ((List<?>) v.get("targets")).get(0), (String) ((List<?>) v.get("targets")).get(1));
            assertThat(r.node().toString()).isEqualTo(((Map<?, ?>) v.get("expect")).get("node"));
            assertThat(r.alreadyExisted()).isFalse();
            assertThat(r.signatureCount()).isEqualTo(2);
            assertThat(TestHg.run(repo, "verify", "-q").rc()).isEqualTo(0);
        });
    }

    @Test
    void prebuiltSignaturesAndExistingCommit() throws Exception {
        with("existing-commit", (repo, hg, v) -> {
            SignResult first = base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0))).call();
            assertThat(first.node().toString()).isEqualTo(((Map<?, ?>) v.get("expect")).get("node"));
            assertThat(first.alreadyExisted()).isTrue(); // the repository already contains this very commit (S-9)
            SignResult again = base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0))).call();
            assertThat(again.node()).isEqualTo(first.node());
            assertThat(again.alreadyExisted()).isTrue();
            assertThat(TestHg.run(repo, "log", "-r", "all()", "-T", "x").out()).hasSize(4);
        });
    }

    @Test
    void signerFailureWritesNothingAndMisuseIsRejected() throws Exception {
        with("first", (repo, hg, v) -> {
            String before = HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i")));
            assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSigner(text -> {
                throw new IllegalStateException("no key");
            }).call()).isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.SIGNATURE));
            assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSigner(text -> new byte[0]).call())
                    .isInstanceOf(HgRejectedException.class);
            assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSigner(text -> "not a signature".getBytes()).call())
                    .isInstanceOf(HgRejectedException.class);
            assertThatThrownBy(() -> base(hg, v).setTargets(List.of()).setSigner(text -> sig(v, 0)).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.EMPTY));
            assertThatThrownBy(() -> base(hg, v).setTargets(List.of(NodeId.fromHex("11".repeat(20)))).setSigner(text -> sig(v, 0)).call())
                    .isInstanceOf(HgLookupException.class);
            assertThat(HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i")))).isEqualTo(before);
            assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0), sig(v, 0))))
                    .isInstanceOf(IllegalArgumentException.class);
            SignCommand both = base(hg, v).setTargets(targets(v)).setSigner(text -> sig(v, 0));
            assertThatThrownBy(() -> both.setSignatures(List.of(sig(v, 0)))).isInstanceOf(IllegalArgumentException.class);
        });
    }

    @Test
    void localSignatureAppendsToLocalsigsEvenWithLeftoverJournal() throws Exception {
        with("local", (repo, hg, v) -> {
            Files.writeString(repo.resolve(".hg/store/journal"), "leftover"); // S02 A-43: a leftover transaction journal does not cause a refusal
            byte[] storeBefore = Files.readAllBytes(repo.resolve(".hg/store/00changelog.i"));
            SignResult r = hg.sign().setLocal(true).setTargets(targets(v)).setSignatures(List.of(sig(v, 0), sig(v, 1))).call();
            assertThat(r.node()).isNull();
            assertThat(r.signatureCount()).isEqualTo(2);
            assertThat(HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/localsigs"))))
                    .isEqualTo(((Map<?, ?>) v.get("expect")).get("localsigs"));
            assertThat(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i"))).isEqualTo(storeBefore);
            assertThat(Files.readString(repo.resolve(".hg/store/journal"))).isEqualTo("leftover");
        });
    }

    @Test
    void bookmarkExpectationMakesTheLaterSignCommitConcurrent() throws Exception {
        with("first", (repo, hg, v) -> {
            NodeId parent = NodeId.fromHex(PARENT);
            hg.bookmark().setName("main").setTarget(parent).call();
            SignResult one = base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0)))
                    .setBookmark("main", new BookmarkExpectation.At(parent)).call();
            assertThat(one.bookmarkMoves()).hasSize(1);
            assertThat(TestHg.run(repo, "bookmarks").out()).contains("main").contains(one.node().toString().substring(0, 12));
            // same parent and same expected target: the bookmark has already moved, so the later call fails as concurrent
            assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0)))
                    .setBookmark("main", new BookmarkExpectation.At(parent)).setMessage("second").call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
            assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0)))
                    .setExpectedParent(NodeId.fromHex(TARGET)).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
        });
    }

    @Test
    void rollbackRemovesTheSignCommit() throws Exception {
        with("first", (repo, hg, v) -> {
            String before = HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i")));
            SignResult r = base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0))).call();
            assertThat(r.node()).isNotNull();
            Rollback.rollback(RepoLayout.open(repo), 0, false);
            assertThat(HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i")))).isEqualTo(before);
            assertThat(TestHg.run(repo, "verify", "-q").rc()).isEqualTo(0);
        });
    }

    @Test
    void signCommitGetsACommitContextForTheJavaPreCommitHook() throws Exception {
        with("first", (repo, hg, v) -> {
            List<CommitContext> seen = new ArrayList<>();
            List<NodeId> tips = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                seen.add(ctx);
                tips.add(ctx.repository().tip().call());
                return true;
            }).build();
            SignResult r = base(hg, v).setTargets(targets(v)).setSigner(text -> sig(v, 0)).setHooks(hooks).call();
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).node()).isEqualTo(r.node());
            assertThat(seen.get(0).operation()).isEqualTo(io.github.search5.hg4j.OperationKind.SIGN);
            assertThat(seen.get(0).env()).containsEntry("HG_HOOKTYPE", "pretxncommit");
            assertThat(tips).containsExactly(r.node());
        });
    }

    @Test
    void commitHooksRunInTheDocumentedOrder() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Map<?, ?> v = vector("first");
        Path root = Vectors.bundle("S12", "repos.tar.xz").freshCopy((String) v.get("repo"));
        try {
            Path repo = root.resolve((String) v.get("repo"));
            Path log = root.resolve("hooks.log");
            StringBuilder rc = new StringBuilder("[hooks]\n");
            for (String t : new String[] {"prewlock", "prelock", "precommit", "pretxnopen", "pretxncommit", "pretxnclose-phase", "pretxnclose",
                "txnclose-phase", "txnclose", "commit"}) {
                rc.append(t).append(" = echo ").append(t).append(" >> ").append(log).append('\n');
            }
            Path rcFile = root.resolve("hg.rc");
            Files.writeString(rcFile, rc.toString());
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", rcFile.toString(), "PATH", "/usr/bin:/bin"))
                    .build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0))).call();
            }
            List<String> lines = Files.readAllLines(log);
            assertThat(lines).containsExactlyInAnyOrder("prewlock", "prelock", "precommit", "pretxnopen", "pretxncommit",
                    "pretxnclose-phase", "pretxnclose", "txnclose-phase", "txnclose", "commit");
            assertThat(lines.indexOf("prewlock")).isLessThan(lines.indexOf("prelock"));
            assertThat(lines.indexOf("pretxncommit")).isLessThan(lines.indexOf("pretxnclose-phase"));
            assertThat(lines.indexOf("pretxnclose-phase")).isLessThan(lines.indexOf("pretxnclose"));
            assertThat(lines.indexOf("txnclose-phase")).isLessThan(lines.indexOf("txnclose"));
            assertThat(lines.get(lines.size() - 1)).isEqualTo("commit");
            // a rejecting pretxncommit hook leaves nothing behind
            Files.writeString(rcFile, "[hooks]\npretxncommit = exit 1\n");
            String before = HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i")));
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                assertThatThrownBy(() -> base(hg, v).setTargets(targets(v)).setSignatures(List.of(sig(v, 0))).setMessage("again").call())
                        .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
            }
            assertThat(HEX.formatHex(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i")))).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
