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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.LfsServing;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * SEC (S11 V-2, S10 B-67c, B-87, S14 C-17): for each obsolescence-marker shape (prune, split into several successors,
 * diverged successors, hidden successors, a marker attached to a public changeset, a changeset kept visible by a
 * bookmark, a secret changeset carrying a bookmark), anonymous requests never reveal hidden or secret changesets. A
 * clone by a real hg client receives only revisions that are visible and not secret, and a parent kept visible by a
 * bookmark can still become the parent of a new commit.
 */
class SecHiddenExposureTest {
    private static final String EV = "experimental.evolution=createmarkers,allowunstable";

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().strip();
    }

    private static String child(Path repo, String base, String name) throws Exception {
        hg(repo, "update", "-q", "-C", "-r", base);
        Files.writeString(repo.resolve(name), name + "\n");
        hg(repo, "--config", EV, "commit", "-q", "-A", "-m", "msg-" + name, "-u", "t", "-d", "0 0", name);
        return hg(repo, "--config", EV, "log", "-r", ".", "-T", "{node}");
    }

    private static String get(String url) throws Exception {
        HttpResponse<byte[]> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return new String(r.body(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void marker_모양마다_감춘_것과_secret_이_익명에게_드러나지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("sechidden-");
        try {
            Path repo = work.resolve("r");
            hg(work, "init", repo.toString());
            Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC);
            Files.writeString(repo.resolve("root"), "root\n");
            hg(repo, "commit", "-q", "-A", "-m", "root", "-u", "t", "-d", "0 0");
            String root = hg(repo, "log", "-r", "0", "-T", "{node}");
            Map<String, String> n = new LinkedHashMap<>();
            for (String name : new String[] {"pruned", "split", "s1", "s2", "diverged", "d1", "d2", "pub", "pubnew", "kept", "keptnew",
                "secretmarked", "secretnew", "gone2", "hiddensucc", "secretbm"}) {
                n.put(name, child(repo, root, name));
            }
            hg(repo, "phase", "-q", "--public", "-r", n.get("pub"));
            hg(repo, "--config", EV, "debugobsolete", n.get("pruned"), "--record-parents");
            hg(repo, "--config", EV, "debugobsolete", n.get("split"), n.get("s1"), n.get("s2"));
            hg(repo, "--config", EV, "debugobsolete", n.get("diverged"), n.get("d1"));
            hg(repo, "--config", EV, "debugobsolete", n.get("diverged"), n.get("d2"));
            hg(repo, "--config", EV, "debugobsolete", n.get("pub"), n.get("pubnew"));
            hg(repo, "--config", EV, "debugobsolete", n.get("kept"), n.get("keptnew"));
            hg(repo, "--config", EV, "debugobsolete", n.get("secretmarked"), n.get("secretnew"));
            hg(repo, "--config", EV, "debugobsolete", n.get("gone2"), n.get("hiddensucc"));
            hg(repo, "--config", EV, "debugobsolete", n.get("hiddensucc"), "--record-parents");
            hg(repo, "update", "-q", "-C", "-r", root);
            hg(repo, "--config", EV, "bookmark", "--hidden", "-r", n.get("kept"), "bm-kept");
            hg(repo, "--config", EV, "bookmark", "-r", n.get("secretbm"), "bm-secret");
            hg(repo, "--config", EV, "phase", "--hidden", "-q", "--secret", "--force", "-r", n.get("secretnew"));
            hg(repo, "--config", EV, "phase", "--hidden", "-q", "--secret", "--force", "-r", n.get("secretbm"));
            List<String> shown = hg(repo, "--config", EV, "log", "-r", "not secret()", "-T", "{node}\n").lines().sorted().toList();
            List<String> unseen = new ArrayList<>(n.values());
            unseen.removeAll(shown);
            assertThat(unseen).contains(n.get("pruned"), n.get("split"), n.get("diverged"), n.get("secretnew"), n.get("secretbm"),
                    n.get("gone2"), n.get("hiddensucc"), n.get("secretmarked"));
            assertThat(shown).contains(n.get("pub"), n.get("kept"));

            try (ContainerFx fx = ContainerFx.open((app, base, hl) -> ContainerHost.tomcat(app, base, hl), repo, null, 0,
                    LfsServing.FOLLOW_CONFIG)) {
                    StringBuilder all = new StringBuilder();
                    for (String cmd : new String[] {"heads", "branchmap", "listkeys&namespace=bookmarks",
                        "listkeys&namespace=obsolete", "lookup&key=tip"}) {
                        all.append(get(fx.url() + "?cmd=" + cmd));
                    }
                    assertThat(get(fx.url() + "?cmd=listkeys&namespace=phases")).as("secret 은 없다. 감춘 draft 뿌리는 확정된 예외(S10 B-59)")
                    .doesNotContain(n.get("secretnew"), n.get("secretbm"));
                    // S10 D-6 (B-87): a server that has markers but no evolution setting still answers an empty listkeys obsolete
                    assertThat(Files.size(repo.resolve(".hg/store/obsstore"))).isPositive();
                    assertThat(get(fx.url() + "?cmd=listkeys&namespace=obsolete")).isEmpty();
                    assertThat(all.toString()).contains("bm-kept").doesNotContain("bm-secret").doesNotContain(unseen.toArray(String[]::new));
                    for (String h : unseen) {
                        assertThat(get(fx.url() + "?cmd=known&nodes=" + h).strip()).isEqualTo("0");
                        for (String key : new String[] {h, h.substring(0, 12)}) {
                            assertThat(get(fx.url() + "?cmd=lookup&key=" + key)).startsWith("0 ").doesNotContain("1 " + h);
                        }
                    }
                    Path clone = work.resolve("clone");
                    hg(work, "clone", "-q", "-U", fx.url(), clone.toString());
                    assertThat(hg(clone, "log", "--hidden", "-T", "{node}\n").lines().sorted().toList()).isEqualTo(shown);
                    assertThat(Files.exists(clone.resolve(".hg/store/obsstore"))).isFalse();

                    // S05 W-34a (U-S10-4): when markers exist the server neither advertises nor serves stream, and an hg that asks for --stream still receives only what is visible
                    assertThat(get(fx.url() + "?cmd=capabilities")).doesNotContain("streamreqs", "stream%3Dv2", " stream ");
                    assertThat(get(fx.url() + "?cmd=stream_out")).isEqualTo("1\n");
                    Path streamed = work.resolve("streamed");
                    hg(work, "clone", "-q", "-U", "--stream", fx.url(), streamed.toString());
                    assertThat(hg(streamed, "log", "--hidden", "-T", "{node}\n").lines().sorted().toList()).isEqualTo(shown);

                    for (String name : new String[] {"pruned", "split", "diverged", "gone2"}) {
                        assertThatThrownBy(() -> commitOn(fx, n.get(name)))
                                .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
                    }
                    assertThat(commitOn(fx, n.get("kept"))).isNotNull();
                    assertThat(commitOn(fx, n.get("pub"))).isNotNull();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static NodeId commitOn(ContainerFx fx, String parent) throws Exception {
        return fx.hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(parent))).setUser(new HgUser("t <t@x>")).setMessage("m")
                .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC))
                .addChange(new FileChange.Put("z-" + parent.substring(0, 8), FileContent.of(new byte[] {'z'}), null)).call().node();
    }
}
