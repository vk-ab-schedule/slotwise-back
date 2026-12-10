package ru.vk.itmo.scheduler.slotwise.export;

import ru.vk.itmo.scheduler.slotwise.schedule.VariantService.CalendarEvent;

import java.io.ByteArrayOutputStream;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Writes the iCalendar properties used by the personal calendar export (RFC 5545). */
public final class ICalendar {
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final Pattern INVALID_TEXT_CONTROLS = Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]");

    private ICalendar() {
    }

    public static byte[] write(List<CalendarEvent> events) {
        var file = new ByteArrayOutputStream();
        line(file, "BEGIN:VCALENDAR");
        line(file, "VERSION:2.0");
        line(file, "PRODID:-//SlotWise//Personal Schedule//EN");
        for (var event : events) {
            line(file, "BEGIN:VEVENT");
            line(file, "UID:slotwise-" + event.sessionId() + "-" + event.eventId() + "@vk-ab-schedule");
            line(file, "DTSTAMP:" + UTC.format(event.publishedAt()));
            line(file, "SEQUENCE:" + event.sequence());
            line(file, "DTSTART:" + UTC.format(event.startsAt()));
            line(file, "DTEND:" + UTC.format(event.endsAt()));
            line(file, "SUMMARY:" + escapeText(event.title()));
            var room = event.room();
            String location = room.building() == null || room.building().isBlank()
                    ? room.name() : room.name() + " (" + room.building() + ")";
            line(file, "LOCATION:" + escapeText(location));
            line(file, "END:VEVENT");
        }
        line(file, "END:VCALENDAR");
        return file.toByteArray();
    }

    private static String escapeText(String value) {
        return INVALID_TEXT_CONTROLS.matcher(value).replaceAll(" ")
                .replace("\\", "\\\\")
                .replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n")
                .replace(",", "\\,").replace(";", "\\;");
    }

    private static void line(ByteArrayOutputStream file, String text) {
        byte[] bytes = text.getBytes(UTF_8);
        int offset = 0;
        int available = 75;
        while (bytes.length - offset > available) {
            int end = offset + available;
            // Shift the fold left if the next byte belongs to a character on this line.
            while ((bytes[end] & 0xC0) == 0x80) {
                end--;
            }
            file.write(bytes, offset, end - offset);
            file.write('\r');
            file.write('\n');
            file.write(' ');
            offset = end;
            available = 74;
        }
        file.write(bytes, offset, bytes.length - offset);
        file.write('\r');
        file.write('\n');
    }
}
