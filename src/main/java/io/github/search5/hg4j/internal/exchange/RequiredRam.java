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

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Evaluates the {@code REQUIREDRAM} attribute of a clone bundle or pull bundle manifest line.
 *
 * <p>The value, after percent-decoding, is {@code decimal[.decimal] [unit]} with unit one of {@code b, k, kb, m, mb, g, gb}
 * (any letter case). Without a unit only an integer is allowed. Only spaces and tabs may surround the number and sit before the
 * unit. A line is not used when the required bytes exceed 66% of the physical memory, or when the value cannot be parsed.
 *
 * @implNote The comparison uses {@link BigDecimal} and a non-overflowing form of {@code need <= floor(physical * 66 / 100)}.
 *     Values longer than 1024 characters are not parsed, because the text is chosen by the remote side.
 */
public final class RequiredRam {
    /** Longer values are not parsed (a bound on text that the remote chooses). */
    private static final int MAX_LENGTH = 1024;

    private static final Pattern VALUE = Pattern.compile(
            "[ \\t]*([0-9]+(\\.[0-9]+)?)(?:[ \\t]*(kb?|mb?|gb?|b))?[ \\t]*", Pattern.CASE_INSENSITIVE);

    private RequiredRam() {}

    /**
     * Decides whether a manifest line may be used.
     *
     * @param value the decoded attribute value, or {@code null} when the line has no such attribute
     * @param physicalBytes the physical memory in bytes; 0 or less means unknown, and then every parsable value is allowed
     * @return {@code true} when the line may be used; {@code false} when the value is malformed or needs too much memory
     */
    public static boolean allows(@Nullable String value, long physicalBytes) {
        if (value == null) {
            return true;
        }
        if (value.length() > MAX_LENGTH) {
            return false;
        }
        Matcher m = VALUE.matcher(value);
        if (!m.matches() || m.group(3) == null && m.group(2) != null) {
            return false;
        }
        String unit = m.group(3) == null ? "b" : m.group(3).toLowerCase(Locale.ROOT);
        long scale = switch (unit.charAt(0)) {
            case 'k' -> 1L << 10;
            case 'm' -> 1L << 20;
            case 'g' -> 1L << 30;
            default -> 1;
        };
        // R * 100 > P * 66 without overflow: the largest usable R is floor(P * 66 / 100); the fraction of the product is dropped.
        long largest = physicalBytes <= 0 ? Long.MAX_VALUE : physicalBytes / 100 * 66 + physicalBytes % 100 * 66 / 100;
        BigInteger need = new BigDecimal(m.group(1)).multiply(BigDecimal.valueOf(scale)).toBigInteger();
        return need.compareTo(BigInteger.valueOf(largest)) <= 0;
    }

    /** Returns the physical memory of this machine in bytes as the operating system reports it (not a process or container limit), or 0 when unknown. */
    public static long physicalMemory() {
        return physicalMemory(Path.of("/proc/meminfo"));
    }

    /** Reads {@code meminfo}; when it cannot be read, falls back to the value from the JDK, which may be the container limit. */
    static long physicalMemory(Path meminfo) {
        try {
            for (String line : Files.readAllLines(meminfo)) {
                if (line.startsWith("MemTotal:")) {
                    return Long.parseLong(line.substring("MemTotal:".length()).replace("kB", "").strip()) * 1024;
                }
            }
        } catch (IOException | RuntimeException e) {
            // no /proc on this operating system: use the fallback below
        }
        try {
            if (java.lang.management.ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                return os.getTotalMemorySize();
            }
        } catch (RuntimeException | LinkageError e) {
            // unknown: do not filter
        }
        return 0;
    }
}
