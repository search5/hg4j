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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.exchange.BundleSpecException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Implementation of {@link BundleSpec}: validates the text with the internal parser ({@code internal.exchange.BundleSpec}) and keeps the requested text as given. */
final class BundleSpecImpl extends BundleSpec {
    private final String text;
    private final BundleCompression compression;
    private final int version;
    private final boolean stream;
    private final Map<String, String> parameters;

    private BundleSpecImpl(String text, BundleCompression compression, int version, boolean stream,
            Map<String, String> parameters) {
        this.text = text;
        this.compression = compression;
        this.version = version;
        this.stream = stream;
        this.parameters = Map.copyOf(parameters);
    }

    static BundleSpec parseSpec(String spec) throws HgRejectedException {
        Objects.requireNonNull(spec);
        io.github.search5.hg4j.internal.exchange.BundleSpec parsed;
        try {
            parsed = io.github.search5.hg4j.internal.exchange.BundleSpec.parse(
                    spec.replaceAll("(?i);obsolescence(version=[^;]*|=(1|yes|true|on|always|0|no|false|off|never)(?=;|$))", ""), true); // obsolescence markers are not carried
        } catch (BundleSpecException e) {
            throw new HgRejectedException(e.getMessage(), HgErrorKind.USAGE, e);
        }
        BundleCompression c = switch (parsed.compression()) {
            case NONE -> BundleCompression.NONE;
            case GZIP -> BundleCompression.GZIP;
            case BZIP2 -> BundleCompression.BZIP2;
            case ZSTD -> BundleCompression.ZSTD;
        };
        String[] parts = spec.split(";");
        String head = parts[0].toLowerCase(Locale.ROOT);
        int version = 0;
        if (head.equals("streamv2") || parsed.stream()) {
            version = 2;
        } else if (head.endsWith("-v1") || head.equals("v1")) {
            version = 1;
        } else if (head.endsWith("-v2") || head.equals("v2") || head.equals("bundle2")) {
            version = 2;
        } else if (head.endsWith("-v3") || head.equals("v3")) {
            version = 3;
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) {
                params.put(parts[i].substring(0, eq), parts[i].substring(eq + 1));
            }
        }
        return new BundleSpecImpl(spec, c, version, parsed.stream(), params);
    }

    static BundleSpec ofParts(BundleCompression compression, int version) {
        if (version < 0 || version > 3) {
            throw new IllegalArgumentException("bundle version " + version);
        }
        String c = compression.name().toLowerCase(Locale.ROOT);
        String text = version == 0 ? c : c + "-v" + version;
        try {
            return parseSpec(text);
        } catch (HgRejectedException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    @Override
    public BundleCompression compression() {
        return compression;
    }

    @Override
    public int version() {
        return version;
    }

    @Override
    public boolean isStream() {
        return stream;
    }

    @Override
    public Map<String, String> parameters() {
        return parameters;
    }

    @Override
    public String asString() {
        return text;
    }

    /** Value comparison: equal if the requested text is equal ({@code equals} of the result record {@code BundleResult} uses this). */
    @Override
    public boolean equals(Object o) {
        return o instanceof BundleSpecImpl other && text.equals(other.text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }

    @Override
    public String toString() {
        return text;
    }

    /** The requested text, passed as is to the internal parser. */
    String requested() {
        return text;
    }
}
