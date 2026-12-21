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
package io.github.search5.hg4j.internal.diff;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Date text used in diff headers, such as {@code Sun Sep 09 02:48:20 2001 +0100}. Day and month names are always English and
 * do not depend on the default locale. Stateless and thread-safe.
 */
public final class DiffDates {
    private static final String[] DAYS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    private static final String[] MONTHS = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    private DiffDates() {}

    /** The Unix epoch in UTC: {@code Thu Jan 01 00:00:00 1970 +0000}. */
    public static final String EPOCH = "Thu Jan 01 00:00:00 1970 +0000";

    /**
     * Formats a stored timestamp in its own time zone.
     *
     * @param time seconds since the Unix epoch
     * @param tzWest time zone offset in seconds, positive west of UTC (the stored form); the printed sign is reversed
     * @return the date text
     */
    public static String format(long time, int tzWest) {
        LocalDateTime t = LocalDateTime.ofEpochSecond(time - tzWest, 0, ZoneOffset.UTC);
        int east = -tzWest;
        int abs = Math.abs(east);
        return String.format(java.util.Locale.ROOT, "%s %s %02d %02d:%02d:%02d %04d %s%02d%02d", DAYS[t.getDayOfWeek().getValue() - 1],
                MONTHS[t.getMonthValue() - 1], t.getDayOfMonth(), t.getHour(), t.getMinute(), t.getSecond(), t.getYear(),
                east < 0 ? "-" : "+", abs / 3600, abs % 3600 / 60);
    }
}
