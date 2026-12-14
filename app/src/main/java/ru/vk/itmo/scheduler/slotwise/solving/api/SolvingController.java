package ru.vk.itmo.scheduler.slotwise.solving.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import ru.vk.itmo.scheduler.slotwise.auth.AccountPrincipal;
import ru.vk.itmo.scheduler.slotwise.common.api.ApiPaths;
import ru.vk.itmo.scheduler.slotwise.solving.SolverJobEvents;
import ru.vk.itmo.scheduler.slotwise.solving.SolvingService;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.PrecheckRequest;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.PrecheckResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.RescheduleAffectedResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.RescheduleRequest;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolveRequest;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolverDescriptorResponse;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolverJobResponse;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping(produces = "application/json")
@PreAuthorize("hasRole('ORGANIZER')")
@Tag(name = "Solving", description = "ORGANIZER: calculation and job status for owned sessions")
public class SolvingController {
    private final SolvingService solving;
    private final SolverJobEvents jobEvents;

    @GetMapping(ApiPaths.SOLVERS)
    @Operation(operationId = "listSolvers", summary = "List solver capabilities",
            description = "ORGANIZER. Lists known algorithms and their availability on this deployment; "
                    + "an unavailable algorithm cannot be launched. No calculation is started.")
    public List<SolverDescriptorResponse> listSolvers() {
        return solving.solvers();
    }

    @PostMapping(ApiPaths.SESSIONS + "/{id}/precheck")
    @Operation(operationId = "precheckSession", summary = "Check planning input before solving",
            description = "ORGANIZER owner only. Checks expectedInputVersion against the current session input "
                    + "version (409 STALE_INPUT_VERSION on mismatch), then reports basic problems linked to events, "
                    + "people and rooms: the M6 prechecks, INCOMPLETE_EVENTS that do not take part in solving and "
                    + "NOT_RESPONDED participants. Missing responses are warnings: those people remain available during working hours except "
                    + "for known timetable commitments. Problems do not prohibit a subsequent solve. "
                    + "Does not modify data or start a job; diagnostics do not prove infeasibility.")
    public PrecheckResponse precheckSession(@PathVariable("id") @Min(1) long id,
                                            @Valid @RequestBody PrecheckRequest request,
                                            @AuthenticationPrincipal AccountPrincipal organizer) {
        return solving.precheck(id, organizer.getAccountId(), request);
    }

    @PostMapping(ApiPaths.SESSIONS + "/{id}/solve")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(operationId = "solveSession", summary = "Queue a manual calculation",
            description = "ORGANIZER owner only. A mismatched input version returns 409 STALE_INPUT_VERSION, "
                    + "and an unavailable algorithm returns 409 SOLVER_UNAVAILABLE. Returns an active job of the "
                    + "session first. Otherwise it reuses a completed job for the same input, algorithm, parameters "
                    + "and base variant version, or queues a new one. A new run records whether collection was open "
                    + "or responses were missing at launch. Any signed seed is valid. The optional baseVariantId "
                    + "must belong to the session (404 VARIANT_NOT_FOUND). Its assignments provide the S5 baseline "
                    + "and its locks remain in the new draft. Conflicting locks return 409 PINNED_CONFLICT with issues. "
                    + "Poll getSolverJob for progress and quality. A valid solution creates a draft; a run without "
                    + "a solution completes with NO_SOLUTION. Publication is a separate operation.")
    public SolverJobResponse solveSession(@PathVariable("id") @Min(1) long id,
                                          @Valid @RequestBody SolveRequest request,
                                          @AuthenticationPrincipal AccountPrincipal organizer) {
        long user = organizer.getAccountId();
        long job = solving.enqueue(id, user, request);
        return solving.job(job, user);
    }

    @GetMapping(ApiPaths.JOBS + "/{id}")
    @Operation(operationId = "getSolverJob", summary = "Poll calculation status and progress",
            description = "ORGANIZER owner of the job's session only; inaccessible jobs return 404. "
                    + "QUEUED, RUNNING, COMPLETED, FAILED and CANCELLED describe execution, while solveStatus "
                    + "describes the solver result. COMPLETED may have NO_SOLUTION and a null resultId; only FAILED "
                    + "denotes a technical error. A completed feasible or optimal result links to a draft variant. "
                    + "Unavailable progress, quality, queue position, error, result and timestamps are explicit nulls. "
                    + "Completed quality and solveStatus describe the original calculation. "
                    + "Progress is the elapsed share of the time limit. Error codes: SOLVER_FAILED, and INTERRUPTED "
                    + "for jobs left unfinished by a server restart; both may be launched again.")
    public SolverJobResponse getSolverJob(@PathVariable("id") @Min(1) long id,
                                          @AuthenticationPrincipal AccountPrincipal organizer) {
        return solving.job(id, organizer.getAccountId());
    }

    @GetMapping(ApiPaths.VARIANTS + "/{id}/reschedule/affected")
    @Operation(operationId = "getRescheduleAffected", summary = "Preview events affected by partial rescheduling",
            description = "ORGANIZER owner only; inaccessible variants return 404. Compares the variant against "
                    + "current session data and reports events that must be re-placed (unassigned, newly added, "
                    + "violating hard constraints, or explicitly requested via eventIds), events that stay pinned, "
                    + "detected hard violations, and any conflicts on locked events that must be unlocked first. "
                    + "Does not modify data or start a job.")
    public RescheduleAffectedResponse getRescheduleAffected(
            @PathVariable("id") @Min(1) long id,
            @RequestParam(name = "eventIds", required = false) List<@Min(1) Long> eventIds,
            @AuthenticationPrincipal AccountPrincipal organizer) {
        return solving.rescheduleAffected(id, organizer.getAccountId(), eventIds == null ? List.of() : eventIds);
    }

    @PostMapping(ApiPaths.VARIANTS + "/{id}/reschedule")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(operationId = "rescheduleVariant", summary = "Queue a rescheduling calculation",
            description = "ORGANIZER owner only; inaccessible variants return 404. In PARTIAL mode all unaffected "
                    + "assignments stay pinned (H9) while affected, unassigned and explicitly requested events are "
                    + "re-placed. In MIN_CHANGES mode only explicitly locked events (and, when freezeUnaffectedDays "
                    + "is true, baseline assignments on unaffected days) stay pinned while the solver minimizes "
                    + "changes against the base variant via S5. In both modes only originally locked events stay "
                    + "locked in the resulting draft. Checks expectedInputVersion (409 STALE_INPUT_VERSION), "
                    + "algorithm availability (409 SOLVER_UNAVAILABLE), and locked conflicts (409 PINNED_CONFLICT "
                    + "with issues). Returns an active or matching completed job, or queues a new one. Poll "
                    + "getSolverJob for progress; the base variant is not modified.")
    public SolverJobResponse rescheduleVariant(@PathVariable("id") @Min(1) long id,
                                               @Valid @RequestBody RescheduleRequest request,
                                               @AuthenticationPrincipal AccountPrincipal organizer) {
        long user = organizer.getAccountId();
        long job = solving.reschedule(id, user, request);
        return solving.job(job, user);
    }

    @GetMapping(value = ApiPaths.JOBS + "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(operationId = "streamSolverJob", summary = "Stream calculation status and progress",
            description = "ORGANIZER owner only; inaccessible jobs return 404. Each named job event contains a JSON "
                    + "SolverJobResponse, the same shape as getSolverJob. A subscriber receives the current snapshot, "
                    + "then updates including quality and the terminal result. Close EventSource after COMPLETED, FAILED "
                    + "or CANCELLED. The stream closes if the login session expires or is revoked. "
                    + "A client with a valid session can reconnect after timeout and receive a fresh snapshot.",
            responses = @ApiResponse(responseCode = "200", description = "Server-sent job events",
                    content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE, schema = @Schema(type = "string"))))
    public ResponseEntity<SseEmitter> streamSolverJob(@PathVariable("id") @Min(1) long id,
                                                      @AuthenticationPrincipal AccountPrincipal organizer,
                                                      HttpSession loginSession) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no")
                .body(jobEvents.stream(id, organizer.getAccountId(), loginSession.getId()));
    }
}
