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
package io.github.search5.hg4j.internal.query;

import java.math.BigDecimal;
import java.util.HexFormat;
import java.util.List;

/**
 * One obsolescence marker of the obsstore.
 *
 * @param precursor node of the obsoleted changeset
 * @param successors nodes of the successors; may be empty (prune)
 * @param flags marker flags
 * @param time marker time in seconds since the epoch
 * @param tzSeconds time zone offset in seconds, as Mercurial stores it (format version 1 stores minutes, converted as
 *     minutes * 60)
 * @param parents parent nodes of the precursor; {@code null} means "not recorded", an empty list means "recorded as having no
 *     parents"
 * @param metadata key/value pairs; each element is {@code {key, value}}
 */
public record ObsMarker(byte[] precursor, List<byte[]> successors, int flags, double time, int tzSeconds,
        List<byte[]> parents, List<byte[][]> metadata) {

    /**
     * Renders the marker as one comparison string.
     *
     * @return text of the form {@code prec/succ+succ/flags/time/offsetSeconds/parents/key=value+...} with hex values; {@code -}
     *     stands for "none" and {@code =} for an empty value or an empty parents list
     */
    public String describe() {
        HexFormat hex = HexFormat.of();
        StringBuilder sb = new StringBuilder();
        sb.append(hex.formatHex(precursor)).append('/');
        sb.append(joinNodes(successors, "-")).append('/');
        sb.append(flags).append('/').append(formatTime(time)).append('/').append(tzSeconds).append('/');
        sb.append(parents == null ? "-" : parents.isEmpty() ? "=" : joinNodes(parents, "-")).append('/');
        if (metadata.isEmpty()) {
            sb.append('-');
        } else {
            for (int i = 0; i < metadata.size(); i++) {
                if (i > 0) {
                    sb.append('+');
                }
                sb.append(hx(metadata.get(i)[0])).append('=').append(hx(metadata.get(i)[1]));
            }
        }
        return sb.toString();
    }

    /** Hex text of the bytes; an empty array is written as {@code =}. */
    private static String hx(byte[] b) {
        return b.length == 0 ? "=" : HexFormat.of().formatHex(b);
    }

    private static String joinNodes(List<byte[]> nodes, String empty) {
        if (nodes.isEmpty()) {
            return empty;
        }
        HexFormat hex = HexFormat.of();
        StringBuilder sb = new StringBuilder();
        for (byte[] n : nodes) {
            if (sb.length() > 0) {
                sb.append('+');
            }
            sb.append(hex.formatHex(n));
        }
        return sb.toString();
    }

    /** Shortest round-trippable plain decimal text of the time; integral values still get {@code .0}. */
    static String formatTime(double t) {
        String s = new BigDecimal(Double.toString(t)).toPlainString();
        return s.contains(".") ? s : s + ".0";
    }
}
