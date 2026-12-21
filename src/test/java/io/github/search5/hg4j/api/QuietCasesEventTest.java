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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.spi.HgEvent;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Verifies that the application receives an {@code HgEvent} when the library silently passes over a case (an ignored setting, a hook that is not registered, an exception from a post hook, and so on)
 * (design HgEvent; S05 G-12, S03 H-21a, 5.2, S16 U-S16-3, S12 V-1).
 */
class QuietCasesEventTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static HgEnvironment env(List<HgEvent> sink, HgHooks hooks) {
        var b = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).eventListener(sink::add);
        return (hooks == null ? b : b.hooks(hooks)).build();
    }

    private static Path repoWith(Path work, String hgrc) throws Exception {
        Path repo = work.resolve("r");
        Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env(new CopyOnWriteArrayList<>(), null))).call().close();
        Files.writeString(repo.resolve(".hg/hgrc"), hgrc, StandardCharsets.UTF_8);
        return repo;
    }

    private static List<HgEvent> where(List<HgEvent> all, String key, String value) {
        return all.stream().filter(e -> value.equals(e.attributes().get(key))).toList();
    }

    @Test
    void ignoredConfigKeysAreReportedOnOpenWithoutValues() throws Exception {
        Path work = SafeFiles.newTempDir("quiet1");
        try {
            Path repo = repoWith(work, "[ui]\nssh = ssh -i /secret/key\n[clone-bundles]\nupload-command = /opt/up.sh\n"
                    + "delete-command = /opt/del.sh\n[server]\nview = hidden\n");
            List<HgEvent> events = new CopyOnWriteArrayList<>();
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(events, null)).displayName("team/repo"))) {
                h.tip().call();
            }
            List<HgEvent> ignored = where(events, "kind", "ignored-config");
            assertThat(ignored).extracting(e -> e.attributes().get("key")).containsExactlyInAnyOrder("ui.ssh",
                    "clone-bundles.upload-command", "clone-bundles.delete-command", "server.view");
            assertThat(ignored).allSatisfy(e -> {
                assertThat(e.kind()).isEqualTo(HgEvent.Kind.WARNING);
                assertThat(e.repositoryDisplayName()).isEqualTo("team/repo");
                assertThat(e.message()).doesNotContain("secret").doesNotContain("/opt").doesNotContain(work.toString());
            });
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void noEventsWhenTheKeysAreAbsentOrServedOrTheCharsetIsKnown() throws Exception {
        Path work = SafeFiles.newTempDir("quiet2");
        try {
            Path repo = repoWith(work, "[server]\nview = served\n[ui]\nfallbackencoding = latin-1\n");
            List<HgEvent> events = new CopyOnWriteArrayList<>();
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(events, null)))) {
                h.tip().call();
            }
            assertThat(events).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void anUnknownFallbackCharsetIsReportedOnOpen() throws Exception {
        Path work = SafeFiles.newTempDir("quiet3");
        try {
            Path repo = repoWith(work, "[ui]\nfallbackencoding = no-such-charset-x\n");
            List<HgEvent> events = new CopyOnWriteArrayList<>();
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(events, null)))) {
                h.tip().call();
            }
            assertThat(events).hasSize(1).allSatisfy(e -> {
                assertThat(e.kind()).isEqualTo(HgEvent.Kind.WARNING);
                assertThat(e.attributes()).containsEntry("kind", "unknown-charset").containsEntry("key", "ui.fallbackencoding");
                assertThat(e.message()).doesNotContain("no-such-charset-x");
            });
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void anUnimportableExtensionIsReportedOnOpenWithoutItsValue() throws Exception {
        Path work = SafeFiles.newTempDir("quiet-ext");
        try {
            Path repo = repoWith(work, "[extensions]\nlfs =\nnosuch =\nfrompath = /secret/ext.py\noff = !\n");
            List<HgEvent> events = new CopyOnWriteArrayList<>();
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(events, null)))) {
                h.tip().call();
            }
            List<HgEvent> failed = where(events, "kind", "extension-failed");
            assertThat(failed).extracting(e -> e.attributes().get("key")).containsExactlyInAnyOrder("extensions.nosuch", "extensions.frompath");
            assertThat(failed).allSatisfy(e -> {
                assertThat(e.kind()).isEqualTo(HgEvent.Kind.WARNING);
                assertThat(e.message()).doesNotContain("secret").doesNotContain(work.toString());
            });
            assertThat(events).hasSize(2);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S03 C-24b: when an enabled extension cannot be loaded and required is true, Hg.open fails with CONFIG (a disabled extension, or required without an entry, is unaffected). */
    @Test
    void aRequiredExtensionThatCannotBeImportedFailsTheOpen() throws Exception {
        Path work = SafeFiles.newTempDir("quiet-extreq");
        try {
            Path repo = repoWith(work, "[extensions]\nnosuch =\nnosuch:required = yes\n");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> Hg.open(repo, OpenOptions.defaults().environment(env(new CopyOnWriteArrayList<>(), null))))
                    .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgException.class, e -> {
                        assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.CONFIG);
                        assertThat(e.getMessage()).contains("failed to import extension \"nosuch\"").doesNotContain(work.toString());
                    });
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nnosuch = !\nnosuch:required = yes\nghost:required = yes\nlfs =\nlfs:required = yes\n");
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(new CopyOnWriteArrayList<>(), null)))) {
                h.tip().call();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void anUnregisteredPostJavaHookAndAFailingPostHookAreReported() throws Exception {
        Path work = SafeFiles.newTempDir("quiet4");
        try {
            Path repo = repoWith(work, "[hooks]\ncommit.a = java:nope\ncommit.b = java:boom\n");
            List<HgEvent> events = new CopyOnWriteArrayList<>();
            HgHooks hooks = HgHooks.builder().namedPost("boom", ctx -> {
                throw new IllegalStateException("secret detail");
            }).build();
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(events, hooks)))) {
                h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN).setAllowEmpty(true).call();
            }
            List<HgEvent> hookEvents = where(events, "source", "hooks");
            assertThat(hookEvents).hasSize(2).allSatisfy(e -> {
                assertThat(e.kind()).isEqualTo(HgEvent.Kind.WARNING);
                assertThat(e.message()).doesNotContain("secret detail");
            });
            assertThat(where(hookEvents, "reason", "unregistered-java-hook")).hasSize(1).allSatisfy(
                    e -> assertThat(e.attributes()).containsEntry("hook", "commit.a"));
            assertThat(where(hookEvents, "reason", "post-hook-failed")).hasSize(1).allSatisfy(
                    e -> assertThat(e.attributes()).containsEntry("hook", "commit.b"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void skippedSignatureKeysCarryTheirIndex() throws Exception {
        Path work = SafeFiles.newTempDir("quiet5");
        try {
            Path repo = repoWith(work, "");
            List<HgEvent> events = new CopyOnWriteArrayList<>();
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env(events, null)))) {
                h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN).setAllowEmpty(true).call();
                events.clear();
                try (var c = h.signatures().setKeys(List.of(new byte[] {1, 2, 3}, "x".getBytes(StandardCharsets.US_ASCII))).call()) {
                    for (var ignored : c) {
                        assertThat(ignored).isNotNull();
                    }
                }
            }
            List<HgEvent> sig = where(events, "source", "signatures");
            assertThat(sig).extracting(e -> e.attributes().get("index")).containsExactly("1", "2");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
