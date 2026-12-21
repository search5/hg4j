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
package io.github.search5.hg4j.repo;

import java.util.List;

/** Implementation of {@link OptionCatalog}: the option table for repository creation and server features. */
final class OptionCatalogImpl {
    private OptionCatalogImpl() {}

    static final List<OptionDescriptor> ALL = List.of(
            new OptionDescriptor("usestore", "format.usestore", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.usestore"),
            new OptionDescriptor("usefncache", "format.usefncache", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(new OptionRequirement("usestore", "true")), "option.usefncache"),
            new OptionDescriptor("dotencode", "format.dotencode", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(new OptionRequirement("usefncache", "true")), "option.dotencode"),
            new OptionDescriptor("generaldelta", "format.usegeneraldelta", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.generaldelta"),
            new OptionDescriptor("sparse-revlog", "format.sparse-revlog", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(new OptionRequirement("generaldelta", "true")), "option.sparse-revlog"),
            new OptionDescriptor("revlog-compression", "format.revlog-compression", OptionGroup.FORMAT, OptionValueType.ENUM, List.of("zstd", "zlib"), "zstd",
                    OptionSupport.SUPPORTED, List.of(), "option.revlog-compression"),
            new OptionDescriptor("persistent-nodemap", "format.use-persistent-nodemap", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.persistent-nodemap"),
            new OptionDescriptor("dirstate-v2", "format.use-dirstate-v2", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.dirstate-v2"),
            new OptionDescriptor("dirstate-tracked-hint", "format.use-dirstate-tracked-hint", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.dirstate-tracked-hint"),
            new OptionDescriptor("share-safe", "format.use-share-safe", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(new OptionRequirement("usestore", "true")), "option.share-safe"),
            new OptionDescriptor("bookmarks-in-store", "format.bookmarks-in-store", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(new OptionRequirement("usestore", "true")), "option.bookmarks-in-store"),
            new OptionDescriptor("delta-info-flags", "format.use-delta-info-flags", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.delta-info-flags"),
            new OptionDescriptor("internal-phase", "format.use-internal-phase", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.internal-phase"),
            new OptionDescriptor("revlog-zstd-level", "storage.revlog.zstd.level", OptionGroup.FORMAT, OptionValueType.INTEGER, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.revlog-zstd-level"),
            new OptionDescriptor("treemanifest", "experimental.treemanifest", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.treemanifest"),
            new OptionDescriptor("revlogv2", "experimental.revlogv2", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.revlogv2"),
            new OptionDescriptor("changelog-v2", "format.exp-use-changelog-v2", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.changelog-v2"),
            new OptionDescriptor("copies-side-data", "format.exp-use-copies-side-data-changeset", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.copies-side-data"),
            new OptionDescriptor("archived-phase", "format.exp-archived-phase", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.archived-phase"),
            new OptionDescriptor("fileindex-v1", "format.exp-use-fileindex-v1", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.fileindex-v1"),
            new OptionDescriptor("narrow", "narrowhg-experimental", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.narrow"),
            new OptionDescriptor("automatic-upgrade", "format.use-share-safe.automatic-upgrade-of-mismatching-repositories", OptionGroup.FORMAT, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.UNSUPPORTED, List.of(), "option.automatic-upgrade"),
            new OptionDescriptor("stream-clone", "server.uncompressed", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.stream-clone"),
            new OptionDescriptor("stream-clone-allow-secret", "server.uncompressedallowsecret", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.stream-clone-allow-secret"),
            new OptionDescriptor("prefer-stream", "server.preferuncompressed", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.prefer-stream"),
            new OptionDescriptor("disable-full-bundle", "server.disablefullbundle", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.disable-full-bundle"),
            new OptionDescriptor("clone-bundles", "extensions.clonebundles", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.clone-bundles"),
            new OptionDescriptor("clone-bundle-formats", "clone-bundles.auto-generate.formats", OptionGroup.SERVER, OptionValueType.LIST, List.of("gzip-v2", "zstd-v2", "none-v2", "bzip2-v2"), null,
                    OptionSupport.SUPPORTED, List.of(), "option.clone-bundle-formats"),
            new OptionDescriptor("lfs", "extensions.lfs", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.lfs"),
            new OptionDescriptor("lfs-track", "lfs.track", OptionGroup.SERVER, OptionValueType.LIST, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.lfs-track"),
            new OptionDescriptor("largefiles", "extensions.largefiles", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.SUPPORTED, List.of(), "option.largefiles"),
            new OptionDescriptor("largefiles-minsize", "largefiles.minsize", OptionGroup.SERVER, OptionValueType.INTEGER, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.largefiles-minsize"),
            new OptionDescriptor("largefiles-patterns", "largefiles.patterns", OptionGroup.SERVER, OptionValueType.LIST, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.largefiles-patterns"),
            new OptionDescriptor("publishing", "phases.publish", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.publishing"),
            new OptionDescriptor("concurrent-push-mode", "server.concurrent-push-mode", OptionGroup.SERVER, OptionValueType.ENUM, List.of("check-related", "strict"), "check-related",
                    OptionSupport.SUPPORTED, List.of(), "option.concurrent-push-mode"),
            new OptionDescriptor("bundle1", "server.bundle1", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.bundle1"),
            new OptionDescriptor("bundle1-push", "server.bundle1.push", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.bundle1-push"),
            new OptionDescriptor("bundle1-pull", "server.bundle1.pull", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.bundle1-pull"),
            new OptionDescriptor("bundle1gd", "server.bundle1gd", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.bundle1gd"),
            new OptionDescriptor("bundle1gd-push", "server.bundle1gd.push", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.bundle1gd-push"),
            new OptionDescriptor("bundle1gd-pull", "server.bundle1gd.pull", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.SUPPORTED, List.of(), "option.bundle1gd-pull"),
            new OptionDescriptor("compression-engines", "server.compressionengines", OptionGroup.SERVER, OptionValueType.LIST, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.compression-engines"),
            new OptionDescriptor("zlib-level", "server.zliblevel", OptionGroup.SERVER, OptionValueType.INTEGER, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.zlib-level"),
            new OptionDescriptor("zstd-level", "server.zstdlevel", OptionGroup.SERVER, OptionValueType.INTEGER, List.of(), null,
                    OptionSupport.SUPPORTED, List.of(), "option.zstd-level"),
            new OptionDescriptor("validate", "server.validate", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "true",
                    OptionSupport.FIXED, List.of(), "option.validate"),
            new OptionDescriptor("stream-unbundle", "server.streamunbundle", OptionGroup.SERVER, OptionValueType.BOOLEAN, List.of(), "false",
                    OptionSupport.FIXED, List.of(), "option.stream-unbundle"),
            new OptionDescriptor("server-view", "server.view", OptionGroup.SERVER, OptionValueType.ENUM, List.of("served"), "served",
                    OptionSupport.UNSUPPORTED, List.of(), "option.server-view")
    );
}
