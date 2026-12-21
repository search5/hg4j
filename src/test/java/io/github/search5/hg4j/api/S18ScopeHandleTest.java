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

import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.RevisionSelector;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** S18 U1: the three scope values and sibling handles (RT-1, RT-2, RT-3, RT-59). */
class S18ScopeHandleTest {
    @Test
    void rt1ScopeValues() throws Exception {
        assertThat(V.includesSecret()).isFalse();
        assertThat(V.includesHidden()).isFalse();
        assertThat(S.includesSecret()).isTrue();
        assertThat(S.includesHidden()).isFalse();
        assertThat(B.includesSecret()).isTrue();
        assertThat(B.includesHidden()).isTrue();
        assertThat(new HgScope.IncludingSecretAndHidden()).isEqualTo(B).hasSameHashCodeAs(B);
        assertThat(B).isNotEqualTo(S);
        Path root = S18Support.copy("r");
        try (Hg hg = Hg.open(root.resolve("r"))) {
            assertThat(hg.scope()).isSameAs(V);
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt2OpenWithHiddenScope() throws Exception {
        Path root = S18Support.copy("r");
        try (Hg hg = S18Support.open(root, "r", B)) {
            assertThat(hg.scope()).isEqualTo(B);
            assertThat(S18Support.kind(hg, new RevisionSelector.Rev(2))).isEqualTo("OK");
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt3Siblings() throws Exception {
        Path root = S18Support.copy("r");
        try {
            Hg v = Hg.open(root.resolve("r"));
            Hg s = v.includingSecret();
            Hg b = v.includingSecretAndHidden();
            assertThat(s.scope()).isEqualTo(S);
            assertThat(b.scope()).isEqualTo(B);
            assertThat(s.includingSecretAndHidden().scope()).isEqualTo(B);
            assertThat(b.includingSecret()).isSameAs(b);
            assertThat(b.includingSecretAndHidden()).isSameAs(b);
            assertThat(v.includingSecretAndHidden()).isSameAs(b);
            assertThat(s.includingSecretAndHidden()).isSameAs(b);
            assertThat(v.includingSecret()).isSameAs(s);
            // closing a sibling does not stop the original handle from reading
            b.close();
            assertThat(S18Support.kind(v, new RevisionSelector.Rev(3))).isEqualTo("OK");
            assertThat(S18Support.kind(s, new RevisionSelector.Rev(18))).isEqualTo("OK");
            v.close();
            assertThatThrownBy(() -> s.resolve().setSelector(new RevisionSelector.Rev(3)).call())
                    .isInstanceOf(RuntimeException.class);
            assertThat(HgScope.class.getPermittedSubclasses()).hasSize(3);
        } finally {
            S18Support.delete(root);
        }
    }

    @Test
    void rt59HintDoesNotWidenScope() throws Exception {
        Path root = S18Support.copy("r");
        try (Hg hg = S18Support.open(root, "r", V)) {
            String msg = S18Support.message(hg, new RevisionSelector.Rev(2));
            assertThat(msg).contains("use --hidden");
            assertThat(hg.scope()).isEqualTo(V);
            assertThat(S18Support.message(hg, new RevisionSelector.Rev(2))).isEqualTo(msg);
            assertThat(S18Support.kind(hg, new RevisionSelector.Any("use --hidden"))).isEqualTo("UNKNOWN");
            assertThat(hg.scope()).isEqualTo(V);
        } finally {
            S18Support.delete(root);
        }
    }

    @org.junit.jupiter.api.Test
    void rt60ScopeHasExactlyThreeSubclasses() {
        assertThat(io.github.search5.hg4j.HgScope.class.getPermittedSubclasses()).hasSize(3);
    }
}
