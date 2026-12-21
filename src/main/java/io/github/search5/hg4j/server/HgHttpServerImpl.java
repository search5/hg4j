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
package io.github.search5.hg4j.server;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.http.HttpWire;
import io.github.search5.hg4j.spi.ReadOnlyResolver;
import io.github.search5.hg4j.spi.RemoteUserResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/** Implementation of {@link HgHttpServer}; request handling is done by {@link HttpWire}. It does not change after the configuration is finished. */
final class HgHttpServerImpl extends HgHttpServer {
    private static final long serialVersionUID = 1L;

    private final transient HttpWire wire;

    private HgHttpServerImpl(HttpWire wire) {
        this.wire = wire;
    }

    @Override
    public boolean isWriteRequest(HttpServletRequest request) throws IOException {
        return wire.isWriteRequest(request);
    }

    @Override
    public void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        wire.service(request, response);
    }

    static final class BuilderImpl implements Builder {
        private final Hg repository;
        private final HgServerPolicy policy;
        private final HttpWire.Settings settings = new HttpWire.Settings();

        BuilderImpl(Hg repository, HgServerPolicy policy) {
            this.repository = Objects.requireNonNull(repository);
            this.policy = Objects.requireNonNull(policy);
            ServedRoot.of(repository);
        }

        @Override
        public Builder remoteUser(RemoteUserResolver<HttpServletRequest> resolver) {
            settings.remoteUser = resolver;
            return this;
        }

        @Override
        public Builder readOnlyResolver(ReadOnlyResolver<HttpServletRequest> resolver) {
            settings.readOnly = resolver;
            return this;
        }

        @Override
        public Builder basePath(String path) {
            settings.basePath = path;
            return this;
        }

        @Override
        public Builder lfsServing(LfsServing serving) {
            settings.lfs = Objects.requireNonNull(serving);
            return this;
        }

        @Override
        public Builder enforceWebPermissions(boolean enforce) {
            settings.enforce = enforce;
            return this;
        }

        @Override
        public Builder allowAnonymousPush(boolean allow) {
            settings.allowAnonymousPush = allow;
            return this;
        }

        @Override
        public Builder allowBatchedWrites(boolean allow) {
            settings.allowBatchedWrites = allow;
            return this;
        }

        @Override
        public HgHttpServer build() {
            HttpWire.Settings copy = new HttpWire.Settings();
            copy.basePath = settings.basePath;
            copy.enforce = settings.enforce;
            copy.allowAnonymousPush = settings.allowAnonymousPush;
            copy.allowBatchedWrites = settings.allowBatchedWrites;
            copy.lfs = settings.lfs;
            copy.serverPolicy = policy;
            copy.remoteUser = settings.remoteUser;
            copy.readOnly = settings.readOnly;
            copy.displayName = ServedRoot.displayName(repository);
            return new HgHttpServerImpl(new HttpWire(ServedRoot.of(repository), repository.environment(), policy.hooks(),
                    policy.readOnly(), copy));
        }
    }
}
