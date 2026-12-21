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
package io.github.search5.hg4j.internal.common;

import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import vectors.Hex;
import vectors.Vectors;

/**
 * Manifest listings of the reference repositories ({@code patterns}, {@code shape-bytes} and {@code fileset} in S16 {@code repos.tar.xz}).
 * They are built by reading the unpacked repositories directly with the S01 read implementation (changelog, manifest, filelog); the originals are never modified.
 * Each entry has the shape {@code {path, flag, data}}, with path and data hex-encoded, as in the earlier JSON resource.
 */
final class RepoManifests {
    private static Map<String, Object> root;

    private RepoManifests() {}

    private static synchronized Map<String, Object> root() throws IOException {
        if (root == null) {
            java.nio.file.Path master = Vectors.bundle("S16", "repos.tar.xz").master();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("patterns", paths(entriesAt(master, "patterns", -1, null)));
            m.put("shape-bytes", paths(entriesAt(master, "shape-bytes", -1, null)));
            m.put("patterns-full", entriesAt(master, "patterns", -1, null));
            Map<String, String> copies = new LinkedHashMap<>();
            Map<String, Object> fileset = new LinkedHashMap<>();
            fileset.put("0", entriesAt(master, "fileset", 0, null));
            fileset.put("1", entriesAt(master, "fileset", 1, copies));
            fileset.put("copies1", new LinkedHashMap<Object, Object>(copies));
            m.put("fileset", fileset);
            root = m;
        }
        return root;
    }

    /** The entries of revision {@code rev} (the tip if negative); includes copy markers when {@code copies} is present. */
    private static List<Object> entriesAt(java.nio.file.Path master, String repo, int rev, Map<String, String> copies)
            throws IOException {
        RepoLayout l = RepoLayout.open(master.resolve(repo));
        Revlog cl = Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d"));
        Revlog mf = Revlog.open(l.storeDir().resolve("00manifest.i"), l.storeDir().resolve("00manifest.d"));
        int r = rev < 0 ? cl.count() - 1 : rev;
        String node = new Changelog(cl).read(r).manifest();
        int mrev = mf.find(HexFormat.of().parseHex(node));
        List<Object> out = new ArrayList<>();
        for (ManifestEntry e : ManifestCodec.parse(mf.rawText(mrev))) {
            byte[] idx = StoreFiles.filelogIndex(l, e.path());
            Revlog fr = Revlog.open(StoreFiles.resolve(l, idx), StoreFiles.resolve(l, StoreFiles.dataName(l, idx)));
            Filelog fl = Filelog.of(fr, false);
            int frev = fr.find(HexFormat.of().parseHex(e.node()));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", Hex.encode(e.path()));
            item.put("flag", e.flag());
            item.put("data", Hex.encode(fl.content(frev)));
            out.add(item);
            String src = fl.metadata(frev).get("copy");
            if (copies != null && src != null) {
                copies.put(new String(e.path(), StandardCharsets.ISO_8859_1), src);
            }
        }
        return out;
    }

    private static List<Object> paths(List<Object> full) {
        List<Object> out = new ArrayList<>();
        for (Object o : full) {
            out.add(((Map<?, ?>) o).get("path"));
        }
        return out;
    }

    static Map<String, Object> raw() throws IOException {
        return root();
    }

    /** The tip file paths of the {@code patterns} or {@code shape-bytes} repository. */
    static List<byte[]> files(String repo) throws IOException {
        List<byte[]> out = new ArrayList<>();
        for (Object o : (List<?>) root().get(repo)) {
            out.add(Hex.decode((String) o));
        }
        return out;
    }
}
