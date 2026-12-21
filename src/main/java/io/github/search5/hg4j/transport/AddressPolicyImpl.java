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
package io.github.search5.hg4j.transport;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Immutable implementation of {@link AddressPolicy}. By default local sources are refused and only remote addresses are accepted. */
final class AddressPolicyImpl extends AddressPolicy {
    static final AddressPolicyImpl DEFAULTS = new AddressPolicyImpl(List.of(), List.of(), null, false);

    private final List<String> denied;
    private final List<String> allowed;
    private final @Nullable AddressChecker checker;
    private final boolean allowLocal;

    private AddressPolicyImpl(List<String> denied, List<String> allowed, @Nullable AddressChecker checker, boolean allowLocal) {
        this.denied = List.copyOf(denied);
        this.allowed = List.copyOf(allowed);
        this.checker = checker;
        this.allowLocal = allowLocal;
    }

    @Override
    public List<String> extraDeniedRanges() {
        return denied;
    }

    @Override
    public List<String> allowedRanges() {
        return allowed;
    }

    @Override
    public @Nullable AddressChecker checker() {
        return checker;
    }

    @Override
    public boolean allowLocalSources() {
        return allowLocal;
    }

    static final class BuilderImpl implements Builder {
        private final List<String> denied = new ArrayList<>();
        private final List<String> allowed = new ArrayList<>();
        private @Nullable AddressChecker checker;
        private boolean allowLocal;

        @Override
        public Builder deny(String cidr) {
            denied.add(Objects.requireNonNull(cidr));
            return this;
        }

        @Override
        public Builder allow(String addressOrCidr) {
            allowed.add(Objects.requireNonNull(addressOrCidr));
            return this;
        }

        @Override
        public Builder checker(AddressChecker checker) {
            this.checker = Objects.requireNonNull(checker);
            return this;
        }

        @Override
        public Builder allowLocalSources(boolean allow) {
            this.allowLocal = allow;
            return this;
        }

        @Override
        public AddressPolicy build() {
            for (String r : denied) {
                io.github.search5.hg4j.internal.remote.AddressGuard.checkRangeText(r);
            }
            for (String r : allowed) {
                io.github.search5.hg4j.internal.remote.AddressGuard.checkRangeText(r);
            }
            return new AddressPolicyImpl(denied, allowed, checker, allowLocal);
        }
    }
}
