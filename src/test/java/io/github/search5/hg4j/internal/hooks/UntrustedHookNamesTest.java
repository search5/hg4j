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
 * S03 H-22a: 믿지 않는 파일에만 정의된 훅의 이름이 알려지면 실행기는 그 훅을 돌리지 않는다. 사전(거절할 수 있는) 종류는
 * 동작을 {@code untrusted hook <이름> not executed} 로 거절하고 다른 훅도 돌지 않으며, 사후 종류는 경고만 남기고 믿는 파일의 훅은 돈다.
 * 소유자를 바꿀 수 없는 환경에서도 도는 단위 시험이다(실제 소유자 장면은 {@code UntrustedHooksDockerTest}).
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
