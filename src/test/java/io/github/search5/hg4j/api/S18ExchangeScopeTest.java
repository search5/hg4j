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

import static io.github.search5.hg4j.api.S18Support.B;
import static io.github.search5.hg4j.api.S18Support.S;
import static io.github.search5.hg4j.api.S18Support.V;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector.Node;
import io.github.search5.hg4j.RevisionSelector.Rev;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.exchange.BundleSelector;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;

import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S18 U5: scope rules for bundles and exchange, and the server and hook guards (RT-33 to RT-36, RT-63, RT-64). */
class S18ExchangeScopeTest {
    private static HgEnvironment env(boolean evolutionHint) throws Exception {
        return HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
    }

    private static int visibleCount(Path root, String name) throws Exception {
        {
            int n = 0;
            try (Hg v = S18Support.open(root, name, V)) {
                for (int i = 0;; i++) {
                    try {
                        v.resolve().setSelector(new Rev(i)).call();
                        n++;
                    } catch (HgLookupException e) {
                        if (e.kind() == HgErrorKind.UNKNOWN) {
                            return n;
                        }
                    }
                }
            }
        }
    }

    @Test
    void rt33BundleAllFollowsScope() throws Exception {
        Path root = S18Support.copy("r");
        try {
            int[] expected = {19, 21, 33};
            HgScope[] scopes = {V, S, B};
            for (int i = 0; i < 3; i++) {
                Path out = root.resolve("all" + i + ".hg");
                try (Hg h = S18Support.open(root, "r", scopes[i])) {
                    BundleResult r = h.bundle().setOutput(out).setAll(true).setSpec(BundleSpec.parse("none-v2")).call();
                    assertThat(r.changesetCount()).as(scopes[i].toString()).isEqualTo(expected[i]);
                }
            }
            try (Hg b = S18Support.open(root, "r", B)) {
                NodeId n2 = S18Support.node(b, 2);
                BundleResult one = b.bundle().setOutput(root.resolve("one.hg")).setRevisions(List.of(new Node(n2)))
                        .setSpec(BundleSpec.parse("none-v2")).call();
                assertThat(one.changesetCount()).isEqualTo(3); // revisions 0, 1 and 2
            } catch (AssertionError e) {
                throw e;
            }
            try (Hg b = S18Support.open(root, "r", B)) {
                NodeId n2 = S18Support.node(b, 2);
                for (HgScope sc : new HgScope[] {V, S}) {
                    try (Hg h = S18Support.open(root, "r", sc)) {
                        assertThatThrownBy(() -> h.bundle().setOutput(root.resolve("x.hg")).setRevisions(List.of(new Node(n2))).call())
                                .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
                    }
                }
            }
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt33HiddenBundleWithoutMarkersShowsEverythingOnTheReceivingSide() throws Exception {
        Path root = S18Support.copy("r");
        try {
            Path bundle = root.resolve("b.hg");
            try (Hg b = S18Support.open(root, "r", B)) {
                b.bundle().setOutput(bundle).setAll(true).setSpec(BundleSpec.parse("none-v2")).call();
            }
            Path dst = root.resolve("c2");
            try (Hg d = Hg.init().setDirectory(dst).setOptions(OpenOptions.defaults().environment(env(false))).call()) {
                d.unbundle().setSource(bundle).call();
            }
            Files.createDirectories(root);
            S18Support.open(root, "c2", V).close();
            assertThat(visibleCount(root, "c2")).isEqualTo(33);
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt33MitigationKeepsHiddenWithMarkers() throws Exception {
        Path root = S18Support.copy("r");
        try {
            Path bundle = root.resolve("m.hg");
            OpenOptions evo = OpenOptions.defaults().environment(env(true)).evolutionExchange(true);
            try (Hg b = Hg.open(root.resolve("r"), evo.scope(B))) {
                b.bundle().setOutput(bundle).setAll(true).setObsolescence(true).setSpec(BundleSpec.parse("none-v2")).call();
            }
            Path dst = root.resolve("c3");
            try (Hg d = Hg.init().setDirectory(dst).setOptions(evo).call()) {
                d.unbundle().setSource(bundle).call();
            }
            int n = visibleCount(root, "c3");
            assertThat(n).isLessThan(33);
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt33SelectionWithAnAncestorTheScopeDoesNotShowIsRefused() throws Exception {
        Path root = S18Support.copy("r");
        try {
            OpenRepo repo = OpenRepo.open(root.resolve("r"), env(false));
            RepoState st = RepoState.of(repo);
            Path before = root.resolve("r/.hg/store/00changelog.i");
            long size = Files.size(before);
            assertThatThrownBy(() -> BundleSelector.select(st, rev -> rev != 1, null, List.of(), null, false, false))
                    .isInstanceOfSatisfying(QueryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            assertThat(Files.size(before)).isEqualTo(size);
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt34ForkOfHiddenHandleHasOnlyServedChangesets() throws Exception {
        Path root = S18Support.copy("r");
        try {
            try (Hg b = S18Support.open(root, "r", B)) {
                b.fork().setDestination(root.resolve("fb")).call();
            }
            try (Hg v = S18Support.open(root, "r", V)) {
                v.fork().setDestination(root.resolve("fv")).call();
            }
            assertThat(visibleCount(root, "fb")).isEqualTo(19);
            assertThat(visibleCount(root, "fv")).isEqualTo(19);
            try (Hg fb = S18Support.open(root, "fb", B)) {
                assertThatThrownBy(() -> fb.resolve().setSelector(new Rev(19)).call()).isInstanceOf(HgLookupException.class);
            }
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt35ServersRefuseSecretAndHiddenHandles() throws Exception {
        Path root = S18Support.copy("r");
        try {
            for (HgScope sc : new HgScope[] {S, B}) {
                try (Hg h = S18Support.open(root, "r", sc)) {
                    assertThatThrownBy(() -> HgHttpServer.builder(h, HgServerPolicy.defaults()).build())
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThatThrownBy(() -> HgSshServer.builder(h, HgServerPolicy.defaults()).build())
                            .isInstanceOf(IllegalArgumentException.class);
                }
            }
            try (Hg v = S18Support.open(root, "r", V)) {
                assertThat(HgHttpServer.builder(v, HgServerPolicy.defaults())).isNotNull();
            }
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt36HookViewHasAReadOnlySiblingThatEndsWithTheHook() throws Exception {
        Path work = vectors.SafeFiles.newTempDir("s18hook");
        try {
            OpenOptions o = OpenOptions.defaults().environment(env(false));
            try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(o).call()) {
                HgUser u = new HgUser("T <t@x>");
                var base = hg.commit().setParent(new ParentSpec.Root()).setUser(u).setMessage("base").setAllowEmpty(true).call();
                List<Hg> seen = new ArrayList<>();
                HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                    Hg view = ctx.repository();
                    Hg sib = view.includingSecretAndHidden();
                    seen.add(sib);
                    assertThat(sib.scope()).isEqualTo(B);
                    assertThat(sib.includingSecretAndHidden()).isSameAs(sib);
                    assertThat(sib.tip().call()).isNotNull();
                    assertThatThrownBy(sib::commit).isInstanceOf(IllegalStateException.class);
                    return true;
                }).build();
                hg.commit().setParent(new ParentSpec.Node(base.node())).setUser(u).setMessage("m")
                        .addChange(new FileChange.Put("a.txt", FileContent.of("x".getBytes(StandardCharsets.UTF_8)), null))
                        .setHooks(hooks).call();
                assertThat(seen).hasSize(1);
                assertThatThrownBy(() -> seen.get(0).tip().call()).isInstanceOf(IllegalStateException.class);
            }
        } finally {
            vectors.SafeFiles.deleteTree(work);
        }
    }

    @Test
    void rt63FetchObjectsSourceMustBeDefaultScope() throws Exception {
        Path root = S18Support.copy("r", "r3");
        try {
            try (Hg dst = S18Support.open(root, "r3", V)) {
                for (HgScope sc : new HgScope[] {S, B}) {
                    try (Hg src = S18Support.open(root, "r", sc)) {
                        assertThatThrownBy(() -> dst.fetchObjects().setSourceRepository(src).call()).isInstanceOf(HgRejectedException.class);
                    }
                }
            }
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt64UnbundleOfAHiddenHandleMatchesTheDefaultHandle() throws Exception {
        Path root = S18Support.copy("r");
        try {
            Path bundle = root.resolve("v.hg");
            try (Hg v = S18Support.open(root, "r", V)) {
                v.bundle().setOutput(bundle).setAll(true).setSpec(BundleSpec.parse("none-v2")).call();
            }
            int[] counts = new int[2];
            for (int i = 0; i < 2; i++) {
                Path dst = root.resolve("d" + i);
                try (Hg d = Hg.init().setDirectory(dst).setOptions(OpenOptions.defaults().environment(env(false))).call()) {
                    Hg h = i == 0 ? d : d.includingSecretAndHidden();
                    h.unbundle().setSource(bundle).call();
                }
                counts[i] = visibleCount(root, "d" + i);
            }
            assertThat(counts[1]).isEqualTo(counts[0]).isEqualTo(19);
        } finally {
            S18Support.delete(root);
        }
    }
}
