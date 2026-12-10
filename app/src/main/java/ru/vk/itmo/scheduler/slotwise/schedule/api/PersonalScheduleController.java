package ru.vk.itmo.scheduler.slotwise.schedule.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.vk.itmo.scheduler.slotwise.auth.AccountPrincipal;
import ru.vk.itmo.scheduler.slotwise.common.api.ApiPaths;
import ru.vk.itmo.scheduler.slotwise.export.ICalendar;
import ru.vk.itmo.scheduler.slotwise.schedule.VariantService;
import ru.vk.itmo.scheduler.slotwise.schedule.api.dto.PersonalScheduleResponse;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

@RestController
@RequiredArgsConstructor
@Tag(name = "Personal schedule", description = "STUDENT or TEACHER: their own currently published assignments")
public class PersonalScheduleController {
    private final VariantService variants;

    @GetMapping(value = ApiPaths.MY_SCHEDULE, produces = "application/json")
    @PreAuthorize("hasAnyRole('STUDENT', 'TEACHER')")
    @Operation(operationId = "getPersonalSchedule", summary = "Get my published calendar",
            description = "STUDENT or TEACHER. Identity comes exclusively from the authenticated session; no user "
                    + "override exists. Requires UTC instant boundaries from and to, with from < to; selects events "
                    + "overlapping [from, to) from current published variants across participating sessions. "
                    + "Includes commission participation, changed-event markers, event format, resource and "
                    + "participant names with roles in the event. Times are instants, displayed in the returned "
                    + "user timeZone. Exposes no other person's private availability or credentials. Drafts, "
                    + "superseded variants and unassigned events are excluded. No assignments yields an empty "
                    + "events list, not an error.")
    public PersonalScheduleResponse getPersonalSchedule(@RequestParam("from") Instant from,
                                                        @RequestParam("to") Instant to,
                                                        @AuthenticationPrincipal AccountPrincipal user) {
        requireValidRange(from, to);
        return variants.personal(user.getAccountId(), from, to);
    }

    @GetMapping(value = ApiPaths.MY_SCHEDULE + ".ics", produces = "text/calendar")
    @PreAuthorize("hasAnyRole('STUDENT', 'TEACHER')")
    @Operation(operationId = "exportPersonalSchedule", summary = "Download my published calendar as iCalendar",
            description = "STUDENT or TEACHER. Exports the authenticated person's published assignments overlapping "
                    + "[from, to), including commission participation. Requires instant boundaries with from < to. "
                    + "Event times are UTC and event UIDs remain stable after republication. "
                    + "The file is a snapshot. Re-import behavior, including updating events or creating duplicates, "
                    + "depends on the calendar client.")
    @ApiResponse(responseCode = "200", description = "UTF-8 iCalendar attachment",
            content = @Content(mediaType = "text/calendar", schema = @Schema(type = "string")),
            headers = @Header(name = "Content-Disposition", description = "Attachment named slotwise-schedule.ics",
                    schema = @Schema(type = "string")))
    public ResponseEntity<byte[]> exportPersonalSchedule(@RequestParam("from") Instant from,
                                                          @RequestParam("to") Instant to,
                                                          @AuthenticationPrincipal AccountPrincipal user) {
        requireValidRange(from, to);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "calendar", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("slotwise-schedule.ics").build().toString())
                .cacheControl(CacheControl.noStore())
                .body(ICalendar.write(variants.personalCalendar(user.getAccountId(), from, to)));
    }

    private static void requireValidRange(Instant from, Instant to) {
        if (!from.isBefore(to)) {
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                    "Начало периода должно быть раньше конца");
            problem.setProperty("code", "INVALID_SCHEDULE_RANGE");
            throw new ErrorResponseException(HttpStatus.BAD_REQUEST, problem, null);
        }
    }
}
