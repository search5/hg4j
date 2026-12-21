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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgInternalException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

/** S13 O-11b: an unexpected RuntimeException becomes HgInternalException (INTERNAL), while an IOException stays IO. */
class InternalExceptionMappingTest {
    private static final RuntimeException BUG = new IllegalStateException("secret /srv/repo/path");

    @Test
    void anUnexpectedRuntimeExceptionIsInternalInEveryMapping() {
        assertThatThrownBy(() -> WriteCommands.map(BUG)).isInstanceOfSatisfying(HgInternalException.class, e -> {
            assertThat(e.kind()).isEqualTo(HgErrorKind.INTERNAL);
            assertThat(e.getCause()).isSameAs(BUG);
            assertThat(e.getMessage()).doesNotContain("/srv");
        });
        assertThatThrownBy(() -> ApiSupport.map(BUG)).isInstanceOf(HgInternalException.class);
        assertThatThrownBy(() -> ExchangeCommands.map(BUG, "src")).isInstanceOf(HgInternalException.class);
    }

    @Test
    void anInputOutputErrorStaysIo() {
        HgException w = WriteCommands.map(new IOException("disk"));
        assertThat(w).isInstanceOf(HgRepositoryException.class);
        assertThat(w.kind()).isEqualTo(HgErrorKind.IO);
        assertThat(ApiSupport.map(new UncheckedIOException(new IOException("disk"))).kind()).isEqualTo(HgErrorKind.IO);
        assertThat(ExchangeCommands.map(new IOException("disk"), "src").kind()).isEqualTo(HgErrorKind.IO);
    }

    @Test
    void theInternalExceptionIsNotAHgException() {
        assertThat(HgException.class.isAssignableFrom(HgInternalException.class)).isFalse();
        assertThat(RuntimeException.class.isAssignableFrom(HgInternalException.class)).isTrue();
    }

    @Test
    void anInputErrorIsALimitOrAUsageRejectionNeverInternal() {
        var res = new io.github.search5.hg4j.internal.common.HgInputException(
                io.github.search5.hg4j.internal.common.HgInputException.Kind.RESOURCE, "too many patterns");
        var bad = new io.github.search5.hg4j.internal.common.HgInputException(
                io.github.search5.hg4j.internal.common.HgInputException.Kind.INVALID_PATTERN, "invalid pattern (re): (");
        for (java.util.function.Function<Throwable, HgException> m : java.util.List.<java.util.function.Function<Throwable, HgException>>of(
                WriteCommands::map, ApiSupport::map, t -> ExchangeCommands.map(t, "src"))) {
            HgException a = m.apply(res);
            assertThat(a).isInstanceOf(io.github.search5.hg4j.errors.HgLimitException.class);
            assertThat(a.kind()).isEqualTo(HgErrorKind.RESOURCE);
            HgException b = m.apply(bad);
            assertThat(b).isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class);
            assertThat(b.kind()).isEqualTo(HgErrorKind.USAGE);
        }
    }

    @Test
    void anAlreadyPublicInternalExceptionIsNotWrappedAgainAndACursorFailureIsUnpacked() {
        HgInternalException inner = new HgInternalException("x", BUG);
        assertThatThrownBy(() -> WriteCommands.map(inner)).isSameAs(inner);
        assertThatThrownBy(() -> ApiSupport.map(inner)).isSameAs(inner);
        assertThatThrownBy(() -> ExchangeCommands.map(inner, "src")).isSameAs(inner);
        HgRepositoryException failure = new HgRepositoryException("corrupt", HgErrorKind.CORRUPT);
        var cursor = new io.github.search5.hg4j.errors.HgCursorException(failure);
        assertThat(WriteCommands.map(cursor)).isSameAs(failure);
        assertThat(ApiSupport.map(cursor)).isSameAs(failure);
        assertThat(ExchangeCommands.map(cursor, "src")).isSameAs(failure);
    }

    @Test
    void anUnexpectedFailureInsideACursorLeavesAsTheInternalExceptionNotACursorException() {
        var it = new java.util.Iterator<String>() {
            public boolean hasNext() {
                return true;
            }

            public String next() {
                throw BUG;
            }
        };
        var cursor = ApiSupport.cursor(it, () -> { });
        assertThatThrownBy(() -> cursor.iterator().next()).isInstanceOf(HgInternalException.class);
    }
}
