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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.hooks.HookFixture.Ran;
import org.junit.jupiter.api.Test;

/**
 * S03 H-22a: when the name of a hook defined only in an untrusted file is reported, the runner does not execute that hook. For a pre kind (one that can reject),
 * the operation is rejected with {@code untrusted hook <name> not executed} and no other hook runs; for a post kind only a warning is recorded and the hooks from trusted files still run.
 * This is a unit test that also runs where file ownership cannot be changed (the real-ownership scene is {@code UntrustedHooksDockerTest}).
 */
class UntrustedHookNamesTest {
    @Test
    void aPreHookNameRejectsTheOperationAndRunsNothingElseOfThatType() throws Exception {
        try (HookFixture f = new HookFixture()) {
            ConfigSet cfg = f.config("[hooks]\npretxnopen.ok = echo trusted-ran\n");
            cfg.addUntrustedHook("pretxnopen.t");
            Ran r = f.run(f.runner(cfg, null), "pretxnopen", java.util.Map.of());
            assertThat(r.result().rejected()).isTrue();
            assertThat(r.result().message()).isEqualTo("untrusted hook pretxnopen.t not executed");
            assertThat(r.output()).doesNotContain("trusted-ran");
        }
    }

    @Test
    void aPostHookNameOnlyWarnsAndTrustedHooksStillRun() throws Exception {
        try (HookFixture f = new HookFixture()) {
            ConfigSet cfg = f.config("[hooks]\ntxnclose.ok = echo trusted-ran\n");
            cfg.addUntrustedHook("txnclose.t");
            Ran r = f.run(f.runner(cfg, null), "txnclose", java.util.Map.of());
            assertThat(r.result().rejected()).isFalse();
            assertThat(r.result().warnings()).contains("warning: untrusted hook txnclose.t not executed");
            assertThat(r.output()).isEqualTo("trusted-ran\n");
        }
    }

    @Test
    void otherTypesAreNotAffected() throws Exception {
        try (HookFixture f = new HookFixture()) {
            ConfigSet cfg = f.config("[hooks]\nprelock.ok = echo fine\n");
            cfg.addUntrustedHook("pretxnopen.t");
            Ran r = f.run(f.runner(cfg, null), "prelock", java.util.Map.of());
            assertThat(r.result().rejected()).isFalse();
            assertThat(r.output()).isEqualTo("fine\n");
        }
    }
}
