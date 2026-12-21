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

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dates and time zones.
 *
 * <p>A zone is stored as seconds with positive values west of UTC. Stored dates must fit 32-bit Unix seconds, and the zone
 * offset must lie between -50400 and 43200 seconds.
 *
 * @implNote {@link #parse} is hand-written instead of using a date-time formatter so that the accepted shapes, the
 *     digit-count backtracking, and the error texts match {@code hg debugdate} as observed on Mercurial 7.2.
 */
public final class HgDates {
    private static final long MIN_TIME = -2147483648L;
    private static final long MAX_TIME = 2147483647L;
    private static final long MIN_OFFSET = -50400L;
    private static final long MAX_OFFSET = 43200L;

    private HgDates() {}

    /**
     * Checks the range of a date that is about to be written.
     *
     * @param unixSeconds seconds since the epoch; must fit in a signed 32-bit integer
     * @param offsetSeconds zone offset, positive west of UTC; between -50400 and 43200
     * @throws IllegalArgumentException if either value is out of range
     */
    public static void checkStored(long unixSeconds, long offsetSeconds) {
        if (unixSeconds < MIN_TIME || unixSeconds > MAX_TIME) {
            throw new IllegalArgumentException("date exceeds 32 bits: " + unixSeconds);
        }
        if (offsetSeconds < MIN_OFFSET || offsetSeconds > MAX_OFFSET) {
            throw new IllegalArgumentException("impossible time zone offset: " + offsetSeconds);
        }
    }

    /**
     * Returns the zone offset in force at an instant.
     *
     * @param zone time zone
     * @param unixSeconds seconds since the epoch
     * @return offset in seconds with positive values west of UTC, daylight saving included
     */
    public static int offsetAt(ZoneId zone, long unixSeconds) {
        return -zone.getRules().getOffset(Instant.ofEpochSecond(unixSeconds)).getTotalSeconds();
    }

    /**
     * A parsed date.
     *
     * @param unixSeconds seconds since the epoch
     * @param offsetSeconds zone in seconds, positive west of UTC
     */
    public record Parsed(long unixSeconds, int offsetSeconds) {}

    // ---- date strings ----

    /** Two numbers separated by one space; each may be surrounded by other ASCII white space (tab, line feed, and so on). */
    private static final String PADDED_NUMBER = "[\\t-\\r]*([+-]?\\d+(?:_\\d+)*)[\\t-\\r]*";
    private static final Pattern TWO_NUMBERS = Pattern.compile(PADDED_NUMBER + " " + PADDED_NUMBER);
    /**
     * Trailing zone, as accepted by Mercurial 7.2: a signed four-digit number ({@code +0900}, preceded by optional white
     * space), {@code +09:00} attached without white space, {@code UTC} or {@code GMT} (upper case only, preceded by optional
     * white space), or {@code Z} attached without white space.
     */
    private static final Pattern ZONE_TAIL = Pattern.compile(
        "^(.*?)(?:\\s*([+-])(\\d{2})(\\d{2})|([+-])(\\d{2}):(\\d{2})|\\s*(UTC|GMT)|(Z))$", Pattern.DOTALL);
    // ---- date and time fields ----

    private static final List<String> MONTHS = List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");
    private static final List<String> WEEKDAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");

    private static final List<String> HALVES = List.of("am", "pm");

    /** One numeric field: {@code minDigits..maxDigits} digits, value {@code min..max}. */
    private record Slot(int minDigits, int maxDigits, int min, int max) {}

    private static final Map<Character, Slot> SLOTS = Map.of(
        'Y', new Slot(4, 4, 0, 9999),
        'y', new Slot(2, 2, 0, 99),
        'm', new Slot(1, 2, 1, 12),
        'd', new Slot(1, 2, 1, 31),
        'H', new Slot(1, 2, 0, 23),
        'I', new Slot(1, 2, 1, 12),
        'M', new Slot(1, 2, 0, 59),
        'S', new Slot(1, 2, 0, 61));

    /**
     * Accepted shapes, tried in order; the first one that matches wins.
     *
     * <p>Letters of {@link #SLOTS} are numeric fields, {@code b} a month name, {@code a} a weekday name, {@code p} {@code am}
     * or {@code pm} (any case), {@code _} one or more ASCII white-space characters, {@code T} a {@code T} (any case) or one or
     * more white-space characters; anything else stands for itself. {@code h}, {@code n}, and {@code s} are hour, minute,
     * and second written together without colons, exactly two digits each. Every 24-hour shape with colons has the same
     * 12-hour shape. A 12-hour form without colons (such as {@code 0118pm}) is rejected, as Mercurial 7.2 does.
     */
    private static final List<String> SHAPES = shapes(
        "Y-m-dTH:M:S", "Y-m-dTH:M", "Y-m-dThns", "Y-m-dThn", "Y-m-d",
        "m/d/y", "m/d/Y", "m/d", "m-d",
        "b_d_Y", "b_d", "b_d_H:M:S_Y", "b_d_H:M:S", "b_d_H:M",
        "a_b_d_H:M:S_Y", "a,_d_b_Y_H:M:S",
        "H:M:S", "H:M");

    private static List<String> shapes(String... clock24) {
        List<String> all = new java.util.ArrayList<>(List.of(clock24));
        for (String shape : clock24) {
            if (shape.contains("H:M")) {
                all.add(shape.replace("H:M:S", "I:M:Sp").replace("H:M", "I:Mp"));
            }
        }
        return List.copyOf(all);
    }

    /** Tells whether {@code shape} from {@code at} matches {@code text} from {@code pos} to its end; on success {@code values} holds the field values. */
    private static boolean matches(String shape, int at, String text, int pos, Map<Character, Integer> values) {
        if (at == shape.length()) {
            return pos == text.length();
        }
        char part = shape.charAt(at);
        if (part == 'h' || part == 'n' || part == 's') {
            char field = part == 'h' ? 'H' : part == 'n' ? 'M' : 'S';
            return tryNumber(field, SLOTS.get(field), number(text, pos, 2), shape, at, text, pos + 2, values);
        }
        Slot slot = SLOTS.get(part);
        if (slot != null) {
            return matchesNumber(part, slot, shape, at, text, pos, values);
        }
        switch (part) {
            case 'b', 'a': {
                int index = nameAt(part == 'b' ? MONTHS : WEEKDAYS, text, pos);
                if (index < 0) {
                    return false;
                }
                if (part == 'b') {
                    values.put('m', index + 1);
                }
                return matches(shape, at + 1, text, pos + 3, values);
            }
            case 'p': {
                int half = nameAt(HALVES, text, pos);
                if (half < 0) {
                    return false;
                }
                values.put('p', half);
                return matches(shape, at + 1, text, pos + 2, values);
            }
            case '_':
                return matchesSpaces(shape, at, text, pos, values);
            case 'T':
                if (pos < text.length() && (text.charAt(pos) == 'T' || text.charAt(pos) == 't')) {
                    return matches(shape, at + 1, text, pos + 1, values);
                }
                return matchesSpaces(shape, at, text, pos, values);
            default:
                return pos < text.length() && text.charAt(pos) == part && matches(shape, at + 1, text, pos + 1, values);
        }
    }

    /** Tries the longest digit count first and reads fewer digits if the rest does not match. */
    private static boolean matchesNumber(char part, Slot slot, String shape, int at, String text, int pos,
                                         Map<Character, Integer> values) {
        for (int width = slot.maxDigits(); width >= slot.minDigits(); width--) {
            if (tryNumber(part, slot, number(text, pos, width), shape, at, text, pos + width, values)) {
                return true;
            }
        }
        return false;
    }

    private static boolean tryNumber(char part, Slot slot, int value, String shape, int at, String text, int next,
                                     Map<Character, Integer> values) {
        if (value < slot.min() || value > slot.max()) {
            return false;
        }
        values.put(part, value);
        return matches(shape, at + 1, text, next, values);
    }

    /** Returns the value of {@code width} ASCII digits at {@code pos}, or -1 if there are fewer digits. */
    private static int number(String text, int pos, int width) {
        if (pos + width > text.length()) {
            return -1;
        }
        int value = 0;
        for (int i = pos; i < pos + width; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }

    /** Returns the index of the name that starts at {@code pos} (ASCII case-insensitive), or -1. */
    private static int nameAt(List<String> names, String text, int pos) {
        int width = names.get(0).length();
        if (pos + width > text.length()) {
            return -1;
        }
        StringBuilder word = new StringBuilder(width);
        for (int i = pos; i < pos + width; i++) {
            char c = text.charAt(i);
            word.append(c >= 'A' && c <= 'Z' ? (char) (c - 'A' + 'a') : c);
        }
        return names.indexOf(word.toString());
    }

    /** Matches one or more white-space characters, backing off from the longest run. */
    private static boolean matchesSpaces(String shape, int at, String text, int pos, Map<Character, Integer> values) {
        int end = pos;
        while (end < text.length() && isAsciiSpace(text.charAt(end))) {
            end++;
        }
        for (int next = end; next > pos; next--) {
            if (matches(shape, at + 1, text, next, values)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses a date string the way {@code hg debugdate} does (identical in Mercurial 7.2's standard and Rust builds).
     *
     * <p>The text is two numbers ({@code <unix seconds> <zone seconds>}) or one of the shapes above, optionally followed by a
     * zone ({@code +0900}, {@code UTC}, {@code GMT}, {@code Z}). White space around the text is dropped; an empty text is
     * {@code 0 0} and a text of white space only is an invalid date. Without a zone, the offset of {@code zone} at that time is
     * used (a time that does not exist takes the offset before the gap, an ambiguous time the earlier one). A missing year,
     * month, or day is taken from {@code now} in {@code zone}; a missing hour, minute, or second is 0. {@code now},
     * {@code today}, and {@code yesterday} are accepted in lower case only.
     *
     * @param text date text
     * @param zone zone used when the text has none
     * @param now reference instant for relative and incomplete dates
     * @return the date
     * @throws HgInputException with kind {@code INVALID_PATTERN} for an unparseable text ({@code invalid date: '<text>'}), a
     *     date outside 32 bits, or an offset out of range
     */
    public static Parsed parse(String text, ZoneId zone, Instant now) {
        if (text.isEmpty()) {
            return new Parsed(0, 0);
        }
        String s = strip(text);
        ZoneRules rules = zone.getRules();
        switch (s) {
            case "now":
                return new Parsed(now.getEpochSecond(), offsetAt(zone, now.getEpochSecond()));
            case "today", "yesterday": {
                LocalDate day = now.atZone(zone).toLocalDate();
                if (s.equals("yesterday")) {
                    day = day.minusDays(1);
                }
                return local(day.atStartOfDay(), rules);
            }
            default:
                break;
        }
        Matcher two = TWO_NUMBERS.matcher(s);
        if (two.matches()) {
            BigInteger t = new BigInteger(two.group(1).replace("_", ""));
            BigInteger o = new BigInteger(two.group(2).replace("_", ""));
            return checked(t, o);
        }
        BigInteger zoneSeconds = null;
        String body = s;
        Matcher tail = ZONE_TAIL.matcher(s);
        if (tail.matches()) {
            body = tail.group(1);
            if (tail.group(3) != null || tail.group(6) != null) {
                boolean plain = tail.group(3) != null;
                String sign = plain ? tail.group(2) : tail.group(5);
                int hh = Integer.parseInt(plain ? tail.group(3) : tail.group(6));
                int mm = Integer.parseInt(plain ? tail.group(4) : tail.group(7));
                long east = (hh * 3600L + mm * 60L) * (sign.equals("-") ? -1 : 1);
                zoneSeconds = BigInteger.valueOf(-east);
            } else {
                zoneSeconds = BigInteger.ZERO;
            }
        }
        LocalDateTime ldt = null;
        for (String shape : SHAPES) {
            Map<Character, Integer> values = new HashMap<>();
            if (matches(shape, 0, body, 0, values)) {
                try {
                    ldt = build(values, now.atZone(zone).toLocalDate());
                } catch (DateTimeException e) {
                    throw invalid(s);
                }
                break;
            }
        }
        if (ldt == null) {
            throw invalid(s);
        }
        if (zoneSeconds == null) {
            return local(ldt, rules);
        }
        long unix = ldt.toEpochSecond(ZoneOffset.UTC) + zoneSeconds.longValue();
        return checked(BigInteger.valueOf(unix), zoneSeconds);
    }

    private static Parsed local(LocalDateTime ldt, ZoneRules rules) {
        List<ZoneOffset> valid = rules.getValidOffsets(ldt);
        ZoneOffset off = valid.isEmpty() ? rules.getTransition(ldt).getOffsetBefore() : valid.get(0);
        return checked(BigInteger.valueOf(ldt.toEpochSecond(off)), BigInteger.valueOf(-off.getTotalSeconds()));
    }

    private static Parsed checked(BigInteger unix, BigInteger offset) {
        if (unix.compareTo(BigInteger.valueOf(MIN_TIME)) < 0 || unix.compareTo(BigInteger.valueOf(MAX_TIME)) > 0) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "date exceeds 32 bits: " + unix);
        }
        if (offset.compareTo(BigInteger.valueOf(MIN_OFFSET)) < 0 || offset.compareTo(BigInteger.valueOf(MAX_OFFSET)) > 0) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "impossible time zone offset: " + offset);
        }
        return new Parsed(unix.longValueExact(), offset.intValueExact());
    }

    /** Builds a local date-time from the field values; throws {@link DateTimeException} for a date that is not in the calendar. */
    private static LocalDateTime build(Map<Character, Integer> values, LocalDate today) {
        int year = values.getOrDefault('Y', today.getYear());
        Integer shortYear = values.get('y');
        if (shortYear != null) {
            year = shortYear >= 69 ? 1900 + shortYear : 2000 + shortYear;
        }
        if (year < 1) {
            throw new DateTimeException("range");
        }
        LocalDate date = LocalDate.of(year, values.getOrDefault('m', today.getMonthValue()), values.getOrDefault('d', today.getDayOfMonth()));
        Integer clockHour = values.get('I');
        int hour = clockHour == null ? values.getOrDefault('H', 0) : clockHour % 12 + 12 * values.get('p');
        LocalTime minute = LocalTime.of(hour, values.getOrDefault('M', 0));
        return LocalDateTime.of(date, minute).plusSeconds(values.getOrDefault('S', 0));
    }

    private static HgInputException invalid(String text) {
        return new HgInputException(HgInputException.Kind.INVALID_PATTERN, "invalid date: '" + text + "'");
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    /** Strips ASCII white space only from both ends; a character such as U+3000 stays and makes Mercurial reject the text. */
    private static String strip(String s) {
        int b = 0;
        int e = s.length();
        while (b < e && isAsciiSpace(s.charAt(b))) {
            b++;
        }
        while (e > b && isAsciiSpace(s.charAt(e - 1))) {
            e--;
        }
        return s.substring(b, e);
    }
}
