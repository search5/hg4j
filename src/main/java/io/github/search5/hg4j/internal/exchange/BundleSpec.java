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
package io.github.search5.hg4j.internal.exchange;

import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * A parsed bundle specification of the form {@code <compression>-<type>[;key=value...]}.
 *
 * <p>Compression is one of none, gzip, bzip2, zstd; the type is v1, v2, v3, bundle2 (same as v2) or streamv2. Unknown keys are
 * ignored, while an item that is not {@code key=value} or a boolean with a bad value is refused cleanly.
 *
 * @apiNote {@code packed1}, {@code cg.version=04} and {@code obsolescence} set to a true value are refused because they are not
 *     supported.
 * @implNote Defaults when a part is omitted: the type is v2 for zstd or a generaldelta repository, otherwise v1; compression is
 *     bzip2 (none for stream). Type v1 never carries the cache parts, even when {@code cg.version} turns the bundle into HG20
 *     (as observed in Mercurial 7.2).
 */
public final class BundleSpec {
    private final Compression compression;
    private final boolean bundle1;
    private final boolean stream;
    private final int cgVersion;
    private final boolean changegroup;
    private final boolean phases;
    private final boolean obsolescence;
    private final boolean revbranchcache;
    private final boolean tagsfnodescache;

    private BundleSpec(Compression compression, boolean bundle1, boolean stream, int cgVersion, boolean changegroup,
            boolean phases, boolean obsolescence, boolean revbranchcache, boolean tagsfnodescache) {
        this.compression = compression;
        this.bundle1 = bundle1;
        this.stream = stream;
        this.cgVersion = cgVersion;
        this.changegroup = changegroup;
        this.phases = phases;
        this.obsolescence = obsolescence;
        this.revbranchcache = revbranchcache;
        this.tagsfnodescache = tagsfnodescache;
    }

    private static final String PACKED = "packed bundles cannot be produced by \"hg bundle\"";

    private static Compression compressionOf(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "none" -> Compression.NONE;
            case "gzip" -> Compression.GZIP;
            case "bzip2" -> Compression.BZIP2;
            case "zstd" -> Compression.ZSTD;
            default -> null;
        };
    }

    private static boolean isType(String t) {
        return switch (t) {
            case "v1", "v2", "v3", "bundle2", "streamv2", "packed1" -> true;
            default -> false;
        };
    }

    private static boolean parseBool(String key, String value) throws BundleSpecException {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "1", "yes", "true", "on", "always" -> true;
            case "0", "no", "false", "off", "never" -> false;
            default -> throw new BundleSpecException("invalid boolean value for bundle specification key " + key);
        };
    }

    /**
     * Parses a requested specification.
     *
     * @param requested the specification text
     * @param generalDelta whether the repository uses generaldelta (selects the default type)
     * @return the parsed specification
     * @throws BundleSpecException if the text is invalid or asks for something unsupported
     */
    public static BundleSpec parse(String requested, boolean generalDelta) throws BundleSpecException {
        String[] parts = requested.split(";", -1);
        String head = parts[0];
        Compression comp = null;
        String type = null;
        if (!head.isEmpty()) {
            int dash = head.indexOf('-');
            if (dash >= 0) {
                String c = head.substring(0, dash);
                comp = compressionOf(c);
                if (comp == null) {
                    throw new BundleSpecException(c + " compression is not supported");
                }
                type = head.substring(dash + 1).toLowerCase(Locale.ROOT);
                if (!isType(type)) {
                    throw new BundleSpecException(type + " is not a recognized bundle version");
                }
            } else {
                String low = head.toLowerCase(Locale.ROOT);
                if (compressionOf(low) != null) {
                    comp = compressionOf(low);
                } else if (isType(low)) {
                    type = low;
                } else {
                    throw new BundleSpecException(head + " is not a recognized bundle specification");
                }
            }
        }
        if ("packed1".equals(type)) {
            throw new BundleSpecException(PACKED);
        }
        boolean stream = "streamv2".equals(type);
        if (type == null) {
            type = comp == Compression.ZSTD || generalDelta ? "v2" : "v1";
        }
        if (type.equals("bundle2")) {
            type = "v2";
        }
        if (comp == null) {
            comp = stream ? Compression.NONE : Compression.BZIP2;
        }
        String cgv = null;
        boolean changegroup = true;
        boolean phases = type.equals("v3");
        boolean obs = false;
        boolean rbc = !type.equals("v1"); // type v1 carries no cache parts even when cg.version makes it HG20 (Mercurial 7.2)
        boolean tfc = !type.equals("v1");
        for (int i = 1; i < parts.length; i++) {
            String item = parts[i];
            // An empty piece (trailing ; or ;;) is refused by Mercurial too; it is not key=value, so it is refused below.
            int eq = item.indexOf('=');
            if (eq < 0) {
                throw new BundleSpecException("invalid bundle specification parameter: " + item);
            }
            String key = item.substring(0, eq);
            String value = new String(UrlQuote.unquote(item.substring(eq + 1).getBytes(StandardCharsets.ISO_8859_1)),
                    StandardCharsets.ISO_8859_1);
            switch (key) {
                case "changegroup" -> changegroup = parseBool(key, value);
                case "obsolescence" -> obs = parseBool(key, value);
                case "phases" -> phases = parseBool(key, value);
                case "revbranchcache" -> rbc = parseBool(key, value);
                case "tagsfnodescache" -> tfc = parseBool(key, value);
                case "cg.version" -> cgv = value;
                case "stream" -> {
                    // An empty stream= means a normal bundle, and V2 in any letter case is accepted (Mercurial 7.2).
                    if (!value.isEmpty()) {
                        if (!value.equalsIgnoreCase("v2")) {
                            throw new BundleSpecException("unknown stream version " + value);
                        }
                        stream = true;
                    }
                }
                default -> { }
            }
        }
        if (obs) {
            throw new BundleSpecException("obsolescence markers are not supported");
        }
        int cg = switch (type) {
            case "v1" -> 1;
            case "v3" -> 3;
            default -> 2;
        };
        if (cgv != null) { // cg.version=02 on v1 gives HG20 with changegroup 02 (Mercurial 7.2)
            cg = switch (cgv) {
                case "01" -> 1;
                case "02" -> 2;
                case "03" -> 3;
                default -> throw new BundleSpecException("repository does not support bundle version " + cgv);
            };
        }
        boolean b1 = cg == 1 && !stream;
        if (b1 && comp == Compression.ZSTD) {
            throw new BundleSpecException("compression engine zstd is not supported on v1 bundles");
        }
        if (b1) {
            phases = false;
        }
        return new BundleSpec(comp, b1, stream, cg, changegroup, phases, obs, rbc, tfc);
    }

    /**
     * Adapts the specification to the repository requirements.
     *
     * @param requirements the repository requirement names
     * @return this specification, or one with changegroup version 03 when the repository uses LFS and the version was 02
     * @throws BundleSpecException if the repository uses LFS and the version is 01
     */
    public BundleSpec forRepository(Set<String> requirements) throws BundleSpecException {
        if (stream || !requirements.contains("lfs")) {
            return this;
        }
        if (cgVersion == 1) {
            throw new BundleSpecException("repository does not support bundle version 01");
        }
        if (cgVersion == 2) {
            return new BundleSpec(compression, false, false, 3, changegroup, phases, obsolescence, revbranchcache,
                    tagsfnodescache);
        }
        return this;
    }

    /** Returns the compression. */
    public Compression compression() {
        return compression;
    }

    /** Returns whether the result is an HG10 file (a single version 01 changegroup). */
    public boolean bundle1() {
        return bundle1;
    }

    /** Returns whether the result is a STREAM2 file. */
    public boolean stream() {
        return stream;
    }

    /** Returns the changegroup version (1, 2 or 3). */
    public int changegroupVersion() {
        return cgVersion;
    }

    /** Returns whether a changegroup part is included. */
    public boolean changegroup() {
        return changegroup;
    }

    /** Returns whether a phase-heads part is included. */
    public boolean phases() {
        return phases;
    }

    /** Returns whether obsolescence markers are requested (always {@code false} for a parsed specification). */
    public boolean obsolescence() {
        return obsolescence;
    }

    /** Returns whether the revision-branch cache part is included. */
    public boolean revbranchcache() {
        return revbranchcache;
    }

    /** Returns whether the tags filenode cache part is included. */
    public boolean tagsfnodescache() {
        return tagsfnodescache;
    }

    /**
     * Returns the specification text in the form {@code hg debugbundle --spec} prints.
     *
     * @param streamRequirements the requirement list appended (quoted) for a stream bundle; ignored otherwise
     * @return the text
     */
    public String describe(String streamRequirements) {
        String c = compression.name().toLowerCase(Locale.ROOT);
        if (stream) {
            String q = new String(UrlQuote.quote(streamRequirements.getBytes(StandardCharsets.ISO_8859_1)),
                    StandardCharsets.ISO_8859_1);
            return c + "-v2;stream=v2;requirements%3D" + q;
        }
        if (bundle1) {
            return c + "-v1";
        }
        StringBuilder sb = new StringBuilder(c).append("-v2");
        if (cgVersion == 3) {
            sb.append(";cg.version=03");
        }
        if (!changegroup) {
            sb.append(";changegroup=no");
        }
        return sb.toString();
    }

}
