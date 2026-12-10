package ru.vk.itmo.scheduler.slotwise.export;

import org.junit.jupiter.api.Test;
import ru.vk.itmo.scheduler.slotwise.schedule.VariantService.CalendarEvent;
import ru.vk.itmo.scheduler.slotwise.schedule.api.dto.ScheduleRoomResponse;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class ICalendarTests {
    @Test
    void writesUtcDatesAndFoldsEscapedUtf8Text() {
        String title = "А".repeat(33) + "🎓, защита; группа\\1\r\nEND:VEVENT";
        var uid = UUID.fromString("cdc4655c-8363-4197-a5ae-cae1ccf6fcf0");
        var event = new CalendarEvent(uid, title, new ScheduleRoomResponse(1L, "301", "Корпус", false),
                Instant.parse("2027-01-22T17:00:00+03:00"), Instant.parse("2027-01-22T17:30:00+03:00"),
                Instant.parse("2027-01-15T13:00:00Z"), 2);

        String file = new String(ICalendar.write(List.of(event)), UTF_8);
        assertThat(file).startsWith("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n").endsWith("END:VCALENDAR\r\n");
        assertThat(file.split("\r\n")).allSatisfy(line ->
                assertThat(line.getBytes(UTF_8).length).isLessThanOrEqualTo(75));
        assertThat(file).contains("\r\n 🎓").doesNotContain("\uFFFD");

        String unfolded = file.replace("\r\n ", "");
        assertThat(unfolded).contains(
                "\r\nUID:" + uid + "\r\n",
                "\r\nDTSTAMP:20270115T130000Z\r\n",
                "\r\nSEQUENCE:2\r\n",
                "\r\nDTSTART:20270122T140000Z\r\n",
                "\r\nDTEND:20270122T143000Z\r\n",
                "\r\nSUMMARY:" + "А".repeat(33) + "🎓\\, защита\\; группа\\\\1\\nEND:VEVENT\r\n",
                "\r\nLOCATION:301 (Корпус)\r\n");
    }
}
