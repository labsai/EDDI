/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo.codec;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.DateDeserializers;
import com.fasterxml.jackson.databind.util.StdDateFormat;

import java.io.IOException;
import java.util.Date;

/**
 * Reads a {@link Date} the BSON mapper wrote —
 * {@code 2026-11-18T11:47:19.620+00:00}, what {@link StdDateFormat} produces in
 * UTC with {@code WRITE_DATES_AS_TIMESTAMPS} off — with fixed-position
 * arithmetic instead of {@link StdDateFormat}'s regex and calendar. Every
 * stored step result carries such a timestamp, and parsing them was a
 * measurable share of loading a conversation.
 * <p>
 * Only that exact shape takes the fast path, and only when it denotes a valid
 * Gregorian instant (month, day of month, hour, minute and second in range, a
 * year from 1600 on, where the proleptic and the Julian-switching calendar
 * agree). Anything else — another ISO form, an offset other than
 * {@code +00:00}, a number, an embedded BSON datetime, a padded or empty
 * string, a value {@link StdDateFormat} would only accept leniently, garbage —
 * goes to the standard {@link DateDeserializers.DateDeserializer} unchanged, so
 * the result, or the exception, is the one Jackson gives. A {@code @JsonFormat}
 * pattern on a property contextualises to the standard deserializer as well
 * ({@code withDateFormat} returns the base class). Nothing about what is
 * written changes.
 */
public class StoredDateDeserializer extends DateDeserializers.DateDeserializer {

    private static final int LENGTH = 29;
    private static final long MILLIS_PER_DAY = 86_400_000L;

    public StoredDateDeserializer() {
        super();
    }

    @Override
    protected Date _parseDate(JsonParser p, DeserializationContext ctxt) throws IOException {
        if (_customFormat == null && p.hasToken(JsonToken.VALUE_STRING) && ctxt.getConfig().getDateFormat() instanceof StdDateFormat) {
            long millis = parse(p.getText());
            if (millis != Long.MIN_VALUE) {
                return new Date(millis);
            }
        }
        return super._parseDate(p, ctxt);
    }

    /**
     * Epoch milliseconds of {@code text} when it has exactly the written shape and
     * denotes a valid instant; {@link Long#MIN_VALUE} otherwise.
     */
    static long parse(String text) {
        if (text == null || text.length() != LENGTH || text.charAt(4) != '-' || text.charAt(7) != '-' || text.charAt(10) != 'T'
                || text.charAt(13) != ':' || text.charAt(16) != ':' || text.charAt(19) != '.' || !text.startsWith("+00:00", 23)) {
            return Long.MIN_VALUE;
        }
        int year = digits(text, 0, 4);
        int month = digits(text, 5, 2);
        int day = digits(text, 8, 2);
        int hour = digits(text, 11, 2);
        int minute = digits(text, 14, 2);
        int second = digits(text, 17, 2);
        int millis = digits(text, 20, 3);
        // digits() answers -1 for a non-digit, which the lower bounds refuse.
        if (year < 1600 || month < 1 || month > 12 || day < 1 || day > daysInMonth(year, month) || hour < 0 || hour > 23 || minute < 0
                || minute > 59 || second < 0 || second > 59 || millis < 0) {
            return Long.MIN_VALUE;
        }
        return daysFromEpoch(year, month, day) * MILLIS_PER_DAY + ((hour * 60L + minute) * 60L + second) * 1000L + millis;
    }

    /**
     * The decimal value of {@code count} ASCII digits at {@code from}; -1 if any is
     * not one.
     */
    private static int digits(String text, int from, int count) {
        int value = 0;
        for (int i = from; i < from + count; i++) {
            int digit = text.charAt(i) - '0';
            if (digit < 0 || digit > 9) {
                return -1;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    private static int daysInMonth(int year, int month) {
        return switch (month) {
            case 2 -> (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) ? 29 : 28;
            case 4, 6, 9, 11 -> 30;
            default -> 31;
        };
    }

    /**
     * Days from 1970-01-01 to the given proleptic Gregorian date (H. Hinnant's
     * {@code days_from_civil}).
     */
    private static long daysFromEpoch(int year, int month, int day) {
        int y = month <= 2 ? year - 1 : year;
        int era = Math.floorDiv(y, 400);
        int yearOfEra = y - era * 400;
        int dayOfYear = (153 * (month > 2 ? month - 3 : month + 9) + 2) / 5 + day - 1;
        int dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear;
        return era * 146_097L + dayOfEra - 719_468L;
    }
}
