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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.exchange.ClonebundleManifest;
import io.github.search5.hg4j.internal.exchange.RequiredRam;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Downloads a clone bundle: fetches the manifest, filters it (URL kind, bundle format, stream bundles), sorts it by
 * {@code ui.clonebundleprefers}, downloads only the first entry into a temporary file, and verifies its {@code DIGEST}.
 *
 * <p>A download that cannot start normally falls back to a plain pull when {@code ui.clonebundlefallback} allows it; a download
 * whose content is wrong fails without fallback. Nothing is applied here and nothing stays in the repository: applying happens
 * in one transaction together with the pull that follows.
 *
 * @implNote Only the first usable entry is tried. Entries are kept when the URL is {@code http://} or {@code https://} (lower
 *     case only, as in Mercurial 7.2) or an inline {@code peer-bundle-cache://} entry; other schemes ({@code file:},
 *     {@code ftp:}, {@code largefile://}) are never used. The sort is stable, and a preference earlier in the list weighs more.
 *     When the answer cannot be obtained, no usable manifest is assumed. The digest is checked with SHA-256 if present,
 *     otherwise SHA-512; weaker hashes are not consulted.
 */
final class CloneBundleStep {
    private CloneBundleStep() {}

    /** A usable manifest entry after filtering and sorting. */
    record Candidate(String url, Map<String, String> attrs) {}

    /**
     * Downloads the first usable manifest entry into a temporary file.
     *
     * @param peer the connection to the remote
     * @param downloader HTTP downloader for the bundle URL, or {@code null} if none (then a web URL is rejected)
     * @param wc wire client of the same connection
     * @param respMax upper bound on the manifest answer length
     * @param prefers {@code ui.clonebundleprefers} entries of the form {@code KEY=VALUE}
     * @param fallback whether a failed start of the download may fall back to a pull ({@code ui.clonebundlefallback})
     * @param tmp temporary file to write
     * @param allowStream whether stream bundles are acceptable (only if the application enabled them)
     * @return {@code tmp} with the verified bundle, or {@code null} if there is no usable entry, or the download could not
     *     start and fallback is allowed
     * @throws IOException if the content is wrong ({@code BAD_BUNDLE}), the download failed and fallback is not allowed
     *     ({@code TRANSPORT}), or the address is rejected, cancelled, timed out, or over the limit; the temporary file is
     *     deleted on failure
     */
    static @Nullable Path fetch(Peer peer, @Nullable HttpPeer downloader, WireClient wc, long respMax, List<String> prefers,
            boolean fallback, Path tmp, boolean allowStream) throws IOException {
        byte[] text;
        try {
            text = peer.call(peer.has("clonebundles_manifest") ? "clonebundles_manifest" : "clonebundles", Map.of(), respMax);
        } catch (RemoteException e) {
            if (e.kind() == HgErrorKind.TRANSPORT || e.kind() == HgErrorKind.REMOTE_NOT_FOUND) {
                return null; // an unavailable manifest counts as no manifest
            }
            throw e;
        }
        List<Candidate> list = select(ClonebundleManifest.parse(text), prefers, allowStream);
        if (list.isEmpty()) {
            return null;
        }
        Candidate c = list.get(0);
        try {
            download(peer, downloader, c, tmp);
        } catch (DownloadFailed e) {
            Files.deleteIfExists(tmp);
            if (fallback) {
                return null;
            }
            throw new RemoteException(HgErrorKind.TRANSPORT, "error applying bundle", e);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        return tmp;
    }

    /** The download could not start (connection or status error). If fallback is allowed the caller usually falls back to a pull. */
    private static final class DownloadFailed extends IOException {
        private static final long serialVersionUID = 1L;

        DownloadFailed(Throwable cause) {
            super("download failed", cause);
        }
    }

    /** Filters and sorts manifest entries with stream bundles excluded. */
    static List<Candidate> select(List<ClonebundleManifest.Entry> entries, List<String> prefers) {
        return select(entries, prefers, false);
    }

    /** Filters and sorts manifest entries; with {@code allowStream} the stream formats ({@code none-v2;stream=v2}, {@code none-streamv2}) are kept as candidates too. */
    static List<Candidate> select(List<ClonebundleManifest.Entry> entries, List<String> prefers, boolean allowStream) {
        return select(entries, prefers, allowStream, RequiredRam.physicalMemory());
    }

    /** Same as the shorter overloads, with the physical memory given explicitly for the {@code REQUIREDRAM} check. */
    static List<Candidate> select(List<ClonebundleManifest.Entry> entries, List<String> prefers, boolean allowStream, long physicalMemory) {
        List<Candidate> out = new ArrayList<>();
        for (ClonebundleManifest.Entry e : entries) {
            String url = e.url();
            boolean inline = e.inlineName() != null && !e.inlineName().isEmpty() && e.inlineName().chars().noneMatch(ch -> ch < 0x20);
            // as in Mercurial 7.2, the scheme is accepted only in lower case (HTTP:// is dropped)
            boolean web = url.startsWith("http://") || url.startsWith("https://");
            if (!inline && !web) {
                continue; // largefile://, file:, ftp: and the like are never used
            }
            String spec = e.attributes().get("BUNDLESPEC");
            // an empty value is the same as no BUNDLESPEC (Mercurial accepts such a line)
            if (spec != null && !spec.isEmpty() && !supported(spec, allowStream)) {
                continue;
            }
            if (!RequiredRam.allows(e.attributes().get("REQUIREDRAM"), physicalMemory) || !digestsUsable(e.attributes().get("DIGEST"))) {
                continue;
            }
            out.add(new Candidate(url, e.attributes()));
        }
        // preferences: an earlier one weighs more; ties keep manifest order (stable sort)
        List<String[]> pref = new ArrayList<>();
        for (String item : prefers) {
            int eq = item.indexOf('=');
            if (eq > 0) {
                pref.add(new String[] {item.substring(0, eq).strip(), item.substring(eq + 1).strip()});
            }
        }
        out.sort((a, b) -> {
            for (String[] kv : pref) {
                boolean ma = kv[1].equals(a.attrs().get(kv[0]));
                boolean mb = kv[1].equals(b.attrs().get(kv[0]));
                if (ma != mb) {
                    return ma ? -1 : 1;
                }
            }
            return 0;
        });
        return out;
    }

    /** Digests whose length is checked, with their hexadecimal length. Only these two are used for verification, so values with other names are not length-checked. */
    private static final Map<String, Integer> CHECKED_HEX = Map.of("sha256", 64, "sha512", 128);

    /**
     * Tells whether a {@code DIGEST} attribute is acceptable, as observed in Mercurial 7.2.
     *
     * <p>The value is a comma-separated list of {@code name:hex}. Names are lower-case alphanumerics and the hex part is at
     * least one lower-case hexadecimal digit. Only {@code sha256} (64 digits) and {@code sha512} (128 digits) are length-checked;
     * {@code md5}, {@code sha1}, and unknown names are not. The entry is rejected if one name appears with two different values
     * or if neither {@code sha256} nor {@code sha512} is present. An absent attribute is acceptable.
     */
    private static boolean digestsUsable(@Nullable String value) {
        if (value == null) {
            return true;
        }
        Map<String, String> seen = new java.util.HashMap<>();
        for (String d : value.split(",", -1)) {
            int colon = d.indexOf(':');
            if (colon <= 0) {
                return false;
            }
            String name = d.substring(0, colon);
            String hex = d.substring(colon + 1);
            if (!lowerAlnum(name) || hex.isEmpty() || !hex.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                return false;
            }
            Integer need = CHECKED_HEX.get(name);
            if (need != null && hex.length() != need) {
                return false;
            }
            String prev = seen.put(name, hex);
            if (prev != null && !prev.equals(hex)) {
                return false;
            }
        }
        return seen.containsKey("sha256") || seen.containsKey("sha512");
    }

    private static boolean lowerAlnum(String s) {
        return s.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'z');
    }

    /**
     * Tells whether the compression name and version of a {@code BUNDLESPEC} are known.
     *
     * <p>Stream bundles use the remote's revlog files as they are, so the received content cannot be verified; they are
     * accepted only if the application enabled them: uncompressed {@code none-v2;stream=v2} (which may carry a
     * {@code requirements=...} parameter) and {@code none-streamv2}. Other {@code stream} values, streams with other
     * compression, and {@code packed1} are not used. A plain bundle with a {@code requirements} parameter is not used either.
     */
    private static boolean supported(String spec, boolean allowStream) {
        String[] parts = spec.split(";", -1);
        String[] cv = parts[0].split("-", 2);
        if (cv.length != 2) {
            return false;
        }
        String comp = cv[0].toLowerCase(Locale.ROOT);
        if (!(comp.equals("none") || comp.equals("gzip") || comp.equals("bzip2") || comp.equals("zstd"))) {
            return false;
        }
        boolean streamType = cv[1].equals("streamv2");
        if (!(cv[1].equals("v1") || cv[1].equals("v2") || cv[1].equals("v3") || cv[1].equals("bundle2") || streamType)) {
            return false;
        }
        boolean stream = streamType;
        boolean requirements = false;
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].toLowerCase(Locale.ROOT);
            if (p.indexOf('=') < 0 && !p.startsWith("requirements")) {
                return false; // an argument without a value and an empty item (a doubled or trailing semicolon) make the spec invalid, as in Mercurial
            }
            if (p.equals("stream=")) {
                continue; // an empty value is a plain bundle, not a stream (Mercurial accepts the line too)
            } else if (p.startsWith("stream=")) {
                if (!p.equals("stream=v2")) {
                    return false;
                }
                stream = true;
            } else if (p.startsWith("requirements")) {
                requirements = true;
            }
        }
        if (stream) {
            return allowStream && comp.equals("none") && (cv[1].equals("v2") || cv[1].equals("bundle2") || streamType);
        }
        return !requirements;
    }

    /** Downloads the candidate to {@code tmp} while hashing it, then verifies {@code DIGEST}; an inline entry carries a varint length prefix. */
    private static void download(Peer peer, @Nullable HttpPeer downloader, Candidate c, Path tmp) throws IOException {
        String inline = c.url().startsWith("peer-bundle-cache://") ? c.url().substring("peer-bundle-cache://".length()) : null;
        MessageDigest sha256 = digest("SHA-256");
        MessageDigest sha512 = digest("SHA-512");
        long size;
        InputStream in;
        try {
            if (inline != null) {
                in = peer.stream("get_cached_bundle_inline", WireClient.args("path", inline));
            } else {
                if (downloader == null) {
                    throw new RemoteException(HgErrorKind.ADDRESS_REJECTED, "the address is not allowed");
                }
                in = downloader.download(c.url());
            }
        } catch (RemoteException e) {
            if (e.kind() == HgErrorKind.ADDRESS_REJECTED || e.kind() == HgErrorKind.CANCELLED || e.kind() == HgErrorKind.TIMEOUT
                    || e.kind() == HgErrorKind.LIMIT_EXCEEDED) {
                throw e;
            }
            throw new DownloadFailed(e);
        }
        try (InputStream src = in; OutputStream out = Files.newOutputStream(tmp)) {
            long remaining = -1;
            if (inline != null) {
                remaining = readUvarint(src);
            }
            byte[] buf = new byte[1 << 16];
            long total = 0;
            while (remaining != 0) {
                int want = remaining < 0 ? buf.length : (int) Math.min(buf.length, remaining);
                int n = src.read(buf, 0, want);
                if (n < 0) {
                    if (remaining > 0) {
                        throw new RemoteException(HgErrorKind.BAD_BUNDLE,
                                "stream ended unexpectedly (got " + total + " bytes, expected " + (total + remaining) + ")");
                    }
                    break;
                }
                out.write(buf, 0, n);
                sha256.update(buf, 0, n);
                sha512.update(buf, 0, n);
                total += n;
                if (remaining > 0) {
                    remaining -= n;
                }
            }
            size = total;
        } catch (RemoteException e) {
            throw e;
        } catch (EOFException e) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "stream ended unexpectedly", e);
        } catch (IOException e) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "stream ended unexpectedly", e);
        }
        String want = c.attrs().get("DIGEST");
        if (want != null) {
            // select already checked the format; sha256 is verified if present, otherwise sha512 (weaker hashes are not consulted)
            String expected256 = null;
            String expected512 = null;
            for (String d : want.split(",", -1)) {
                if (d.startsWith("sha256:")) {
                    expected256 = d.substring("sha256:".length());
                } else if (d.startsWith("sha512:")) {
                    expected512 = d.substring("sha512:".length());
                }
            }
            String expected = expected256 != null ? expected256 : expected512;
            String actual = HexFormat.of().formatHex((expected256 != null ? sha256 : sha512).digest());
            if (expected == null || !expected.equals(actual)) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE,
                        "file with digest " + expected + " expected, but " + actual + " found for " + size + " bytes");
            }
        }
    }

    private static long readUvarint(InputStream in) throws IOException {
        long v = 0;
        int shift = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "stream ended unexpectedly (got 0 bytes, expected 1)");
            }
            v |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                return v;
            }
            shift += 7;
            if (shift > 56) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "bad length in the inline bundle");
            }
        }
    }

    private static MessageDigest digest(String name) {
        try {
            return MessageDigest.getInstance(name);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Test hook: selects from manifest text. */
    static List<Candidate> selectText(String manifest, List<String> prefers) {
        return select(ClonebundleManifest.parse(manifest.getBytes(StandardCharsets.ISO_8859_1)), prefers);
    }
}
