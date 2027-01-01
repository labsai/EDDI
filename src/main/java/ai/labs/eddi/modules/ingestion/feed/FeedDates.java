/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The date forms feeds actually carry: RFC 822 (RSS, also HTTP dates) and ISO
 * 8601 (Atom, Dublin Core). Written out by hand so that a wrong weekday, a
 * two-digit year or the machine's locale does not lose a date.
 */
final class FeedDates {

    private static final Pattern RFC_822 = Pattern.compile(
            "(?:[A-Za-z]{2,10},?\\s*)?(\\d{1,2})[\\s-]+([A-Za-z]{3,9})\\.?[\\s-]+(\\d{4}|\\d{2})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?"
                    + "(?:\\s*([A-Za-z]{1,5}|[+-]\\d{2}:?\\d{2}))?(?:\\s*\\([^)]{0,40}\\))?");

    private static final Pattern ISO_8601 = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})(?:(?:[Tt]|\\s+)(\\d{2}):(\\d{2})(?::(\\d{2})(?:[.,](\\d{1,12}))?)?"
                    + "\\s*([Zz]|UTC|GMT|[+-]\\d{2}(?::?\\d{2})?)?)?");

    private static final Map<String, Integer> ZONE_HOURS = Map.ofEntries(
            Map.entry("Z", 0), Map.entry("UT", 0), Map.entry("UTC", 0), Map.entry("GMT", 0),
            Map.entry("EST", -5), Map.entry("EDT", -4), Map.entry("CST", -6), Map.entry("CDT", -5),
            Map.entry("MST", -7), Map.entry("MDT", -6), Map.entry("PST", -8), Map.entry("PDT", -7),
            Map.entry("BST", 1), Map.entry("CET", 1), Map.entry("CEST", 2));

    private static final int MAX_DATE_CHARS = 100;

    private FeedDates() {
    }

    /**
     * The instant, or null when the text is no date in a known form. No zone means
     * UTC.
     */
    static Instant parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.strip();
        if (text.isEmpty() || text.length() > MAX_DATE_CHARS) {
            return null;
        }
        try {
            Matcher iso = ISO_8601.matcher(text);
            if (iso.matches()) {
                int hour = iso.group(4) == null ? 0 : Integer.parseInt(iso.group(4));
                int minute = iso.group(5) == null ? 0 : Integer.parseInt(iso.group(5));
                Instant second = instant(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)),
                        hour, minute, iso.group(6), iso.group(8));
                return second == null ? null : second.plusNanos(nanos(iso.group(7)));
            }
            Matcher rfc = RFC_822.matcher(text);
            if (rfc.matches()) {
                Integer month = month(rfc.group(2));
                if (month == null) {
                    return null;
                }
                int year = Integer.parseInt(rfc.group(3));
                if (rfc.group(3).length() == 2) {
                    year += year < 50 ? 2000 : 1900;
                }
                return instant(year, month, Integer.parseInt(rfc.group(1)), Integer.parseInt(rfc.group(4)),
                        Integer.parseInt(rfc.group(5)), rfc.group(6), rfc.group(7));
            }
            return null;
        } catch (DateTimeException | NumberFormatException e) {
            return null;
        }
    }

    /** The digits of a fraction of a second; past nanoseconds they are dropped. */
    private static int nanos(String fraction) {
        return fraction == null ? 0 : Integer.parseInt((fraction + "00000000").substring(0, 9));
    }

    private static Instant instant(int year, int month, int day, int hour, int minute, String second, String zone) {
        ZoneOffset offset = offset(zone);
        if (offset == null) {
            return null;
        }
        int seconds = second == null ? 0 : Integer.parseInt(second);
        if (seconds > 60) {
            return null;
        }
        // A leap second is valid in both forms and not in java.time.
        return LocalDateTime.of(year, month, day, hour, minute, Math.min(seconds, 59)).toInstant(offset);
    }

    private static ZoneOffset offset(String zone) {
        if (zone == null) {
            return ZoneOffset.UTC;
        }
        if (zone.charAt(0) == '+' || zone.charAt(0) == '-') {
            String digits = zone.substring(1).replace(":", "");
            int hours = Integer.parseInt(digits.substring(0, 2));
            int minutes = digits.length() > 2 ? Integer.parseInt(digits.substring(2)) : 0;
            if (minutes > 59) {
                return null;
            }
            int total = hours * 3600 + minutes * 60;
            return ZoneOffset.ofTotalSeconds(zone.charAt(0) == '-' ? -total : total);
        }
        Integer hours = ZONE_HOURS.get(zone.toUpperCase(Locale.ROOT));
        return hours == null ? null : ZoneOffset.ofHours(hours);
    }

    private static Integer month(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        for (Month month : Month.values()) {
            if (month.name().startsWith(upper)) {
                return month.getValue();
            }
        }
        return null;
    }
}
