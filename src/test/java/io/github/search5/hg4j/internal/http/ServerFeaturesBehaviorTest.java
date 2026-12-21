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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.repo.Bundle1Access;
import io.github.search5.hg4j.repo.BundleFormat;
import io.github.search5.hg4j.repo.ConcurrentPushMode;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Each {@code ServerFeatures} field is written into the configuration, reaches the values the server reads
 * ({@code ServerSettings}), and, where observable, shows up in the actual server response.
 *
 * <p>The expected values were observed by running a real hg 7.2 {@code hg serve} with the same settings: the
 * compression engine list appears as the {@code compression=} line; strict mode drops the {@code checkheads} entry
 * from the bundle2 capabilities; switching streaming off drops the {@code streamreqs=} line; and with
 * {@code disablefullbundle} a {@code --pull} clone fails with {@code server has pull-based clones disabled}.
 */
class ServerFeaturesBehaviorTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void everyFieldReachesTheSettingsTheServerReads() throws Exception {
        Path work = SafeFiles.newTempDir("sfb1");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            hg.configure().setServerFeatures(ServerFeatures.builder().streamClone(true).streamCloneAllowSecret(true).preferStream(true)
                    .disableFullBundle(true).cloneBundles(true).cloneBundleAutoGenerateFormats(List.of(BundleFormat.GZIP_V2, BundleFormat.ZSTD_V2))
                    .lfs(true).lfsTrack("size(\">1MB\")").largefiles(true).largefilesMinSizeMiB(7).largefilesPatterns(List.of("*.bin", "*.iso"))
                    .publishing(false).concurrentPushMode(ConcurrentPushMode.STRICT)
                    .bundle1(new Bundle1Access(false, true, false)).bundle1GeneralDelta(new Bundle1Access(false, false, true))
                    .compressionEngines(List.of("zlib", "none")).zlibLevel(5).zstdLevel(9).revlogZstdLevel(4).build()).call();
            var set = ((io.github.search5.hg4j.internal.config.EffectiveConfig) hg.config()).toConfigSet();
            ServerSettings s = new ServerSettings(set);
            assertThat(s.uncompressed()).isTrue();
            assertThat(s.uncompressedAllowSecret()).isTrue();
            assertThat(s.preferUncompressed()).isTrue();
            assertThat(s.disableFullBundle()).isTrue();
            assertThat(s.concurrentPushMode()).isEqualTo(ServerSettings.ConcurrentPushMode.STRICT);
            assertThat(s.bundle1()).isFalse();
            assertThat(s.bundle1Push()).isTrue();
            assertThat(s.bundle1Pull()).isFalse();
            // On a generaldelta repository the bundle1gd family overrides the bundle1 family (for push the gd side is false, for pull it is true)
            assertThat(s.acceptsLegacyBundle(true, false)).isTrue();
            assertThat(s.acceptsLegacyBundle(false, false)).isFalse();
            assertThat(s.acceptsLegacyBundle(true, true)).isFalse();
            assertThat(s.acceptsLegacyBundle(false, true)).isTrue();
            assertThat(s.compressionEngines()).containsExactly("zlib", "none");
            assertThat(s.zlibLevel()).isEqualTo(5);
            assertThat(s.zstdLevel()).isEqualTo(9);
            // Values written verbatim to the configuration file, as seen by readers outside the server (extensions and their settings)
            assertThat(hg.config().get("phases", "publish")).isIn("false", "no");
            assertThat(hg.config().get("extensions", "clonebundles")).isNotNull();
            assertThat(hg.config().get("clone-bundles", "auto-generate.formats")).isEqualTo("gzip-v2,zstd-v2");
            assertThat(hg.config().get("extensions", "lfs")).isNotNull();
            assertThat(hg.config().get("lfs", "track")).isEqualTo("size(\">1MB\")");
            assertThat(hg.config().get("extensions", "largefiles")).isNotNull();
            assertThat(hg.config().get("largefiles", "minsize")).isEqualTo("7");
            assertThat(hg.config().get("largefiles", "patterns")).isEqualTo("*.bin,*.iso");
            assertThat(hg.config().get("storage", "revlog.zstd.level")).isEqualTo("4");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void featuresChangeTheCapabilitiesTheServerAdvertisesLikeTheRealHg() throws Exception {
        Path work = SafeFiles.newTempDir("sfb2");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call();
                MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, HgServerPolicy.defaults())
                        .enforceWebPermissions(true).build().service(req, res))) {
            String base = RawHttp.get(c.port(), "/?cmd=capabilities").text();
            assertThat(base).contains("compression=zstd,zlib").contains("streamreqs=").contains("checkheads%3Drelated")
                    .doesNotContain("stream-preferred").doesNotContain("largefiles=serve");
            hg.configure().setServerFeatures(ServerFeatures.builder().compressionEngines(List.of("zlib")).build()).call();
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).contains("compression=zlib ").doesNotContain("zstd,zlib");
            hg.configure().setServerFeatures(ServerFeatures.builder().concurrentPushMode(ConcurrentPushMode.STRICT).build()).call();
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).doesNotContain("checkheads");
            hg.configure().setServerFeatures(ServerFeatures.builder().concurrentPushMode(ConcurrentPushMode.CHECK_RELATED).build()).call();
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).contains("checkheads%3Drelated");
            hg.configure().setServerFeatures(ServerFeatures.builder().largefiles(true).preferStream(true).build()).call();
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).contains("largefiles=serve").contains("stream-preferred");
            hg.configure().setServerFeatures(ServerFeatures.builder().lfs(true).build()).call();
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).contains("lfs");
            hg.configure().setServerFeatures(ServerFeatures.builder().streamClone(false).build()).call();
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).doesNotContain("streamreqs=");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void disableFullBundleRefusesAPullBasedFullCloneLikeTheRealHg() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("sfb3");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call();
                MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, HgServerPolicy.defaults())
                        .enforceWebPermissions(true).build().service(req, res))) {
            hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Root()).setUser(new io.github.search5.hg4j.HgUser("t <t@x>"))
                    .setMessage("m").addChange(new io.github.search5.hg4j.write.FileChange.Put("a", io.github.search5.hg4j.FileContent.of(new byte[] {'a'}), null)).call();
            String url = "http://127.0.0.1:" + c.port() + "/";
            var open = TestHg.run(work, "clone", "--pull", url, "ok");
            assertThat(open.rc()).as(open.out()).isZero();
            hg.configure().setServerFeatures(ServerFeatures.builder().disableFullBundle(true).build()).call();
            var refused = TestHg.run(work, "clone", "--pull", url, "refused");
            assertThat(refused.rc()).isNotZero();
            assertThat(refused.out()).contains("server has pull-based clones disabled");
            assertThat(Files.exists(work.resolve("refused/.hg/store/00changelog.i"))).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
