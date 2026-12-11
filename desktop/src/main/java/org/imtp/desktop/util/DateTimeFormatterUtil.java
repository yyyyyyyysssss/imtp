package org.imtp.desktop.util;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

public final class DateTimeFormatterUtil {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    private static final String[] WEEKDAYS = {"", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"};

    private DateTimeFormatterUtil() {
    }

    public static String formatChatTime(long timestampMs) {
        if (timestampMs <= 0) {
            return "";
        }
        ZonedDateTime dt = Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault());
        LocalDate date = dt.toLocalDate();
        LocalDate today = LocalDate.now();
        long days = ChronoUnit.DAYS.between(date, today);
        if (days == 0) {
            return dt.format(TIME_FMT);
        }
        if (days == 1) {
            return "昨天 " + dt.format(TIME_FMT);
        }
        if (days > 1 && days < 7) {
            return WEEKDAYS[date.getDayOfWeek().getValue()] + " " + dt.format(TIME_FMT);
        }
        return dt.format(DATE_FMT);
    }

    public static String formatSessionTime(long timestampMs) {
        if (timestampMs <= 0) {
            return "";
        }
        ZonedDateTime dt = Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault());
        LocalDate date = dt.toLocalDate();
        LocalDate today = LocalDate.now();
        long days = ChronoUnit.DAYS.between(date, today);
        if (days == 0) {
            return dt.format(TIME_FMT);
        }
        if (days == 1) {
            return "昨天";
        }
        if (days > 1 && days < 7) {
            return WEEKDAYS[date.getDayOfWeek().getValue()];
        }
        return dt.format(DATE_FMT);
    }
}
