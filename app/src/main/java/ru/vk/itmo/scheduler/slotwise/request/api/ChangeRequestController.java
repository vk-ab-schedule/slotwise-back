package ru.vk.itmo.scheduler.slotwise.request.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.vk.itmo.scheduler.slotwise.account.AccountRole;
import ru.vk.itmo.scheduler.slotwise.auth.AccountPrincipal;
import ru.vk.itmo.scheduler.slotwise.common.api.ApiPaths;
import ru.vk.itmo.scheduler.slotwise.request.ChangeRequestService;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping(value = ApiPaths.SESSIONS + "/{id}/change-requests", produces = "application/json")
public class ChangeRequestController {
    private final ChangeRequestService requests;

    @GetMapping
    @PreAuthorize("hasAnyRole('STUDENT', 'TEACHER', 'ORGANIZER')")
    @Operation(operationId = "listChangeRequests", summary = "List change requests",
            description = "The session owner sees all requests. A participant sees only their own requests. "
                    + "Affected events reflect the current publication.")
    public List<ChangeRequestResponse> list(@PathVariable("id") @Min(1) long sessionId,
                                            @AuthenticationPrincipal AccountPrincipal user) {
        return requests.list(sessionId, user.getAccountId(), user.getRole() == AccountRole.ORGANIZER);
    }

    @PostMapping("/preview")
    @PreAuthorize("hasAnyRole('STUDENT', 'TEACHER')")
    @Operation(operationId = "previewChangeRequest", summary = "Preview affected published events",
            description = "After collection closes, select an upcoming published event or supply a period. "
                    + "Only the caller's current published assignments are considered, including commission membership. "
                    + "Pass the returned publishedVariantId as expectedPublishedVariantId when submitting.")
    public ChangeRequestPreview.Published preview(@PathVariable("id") @Min(1) long sessionId,
                                                   @Valid @RequestBody ChangeRequestInput request,
                                                   @AuthenticationPrincipal AccountPrincipal user) {
        return requests.preview(sessionId, user.getAccountId(), request);
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('STUDENT', 'TEACHER')")
    @Operation(operationId = "createChangeRequest", summary = "Report new unavailability",
            description = "Returns an existing pending request for the same participant and period, "
                    + "or creates a new request. Returns 409 PUBLICATION_CHANGED if a new variant was published "
                    + "after the preview. Does not change the publication.")
    @ApiResponse(responseCode = "201", description = "Created",
            content = @Content(schema = @Schema(implementation = ChangeRequestResponse.class)))
    @ApiResponse(responseCode = "200", description = "Existing pending request",
            content = @Content(schema = @Schema(implementation = ChangeRequestResponse.class)))
    public ResponseEntity<ChangeRequestResponse> create(@PathVariable("id") @Min(1) long sessionId,
                                                        @Valid @RequestBody ChangeRequestSubmission request,
                                                        @AuthenticationPrincipal AccountPrincipal user) {
        var result = requests.create(sessionId, user.getAccountId(), request);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.request());
    }

    @PatchMapping("/{requestId}")
    @PreAuthorize("hasRole('ORGANIZER')")
    @Operation(operationId = "decideChangeRequest", summary = "Accept or reject a pending request",
            description = "Only the session owner can decide a pending request at the expected version. Accepting "
                    + "registers critical unavailability and increments inputVersion. The publication remains in effect.")
    public ChangeRequestResponse decide(@PathVariable("id") @Min(1) long sessionId,
                                        @PathVariable("requestId") @Min(1) long requestId,
                                        @Valid @RequestBody ChangeRequestDecision request,
                                        @AuthenticationPrincipal AccountPrincipal user) {
        return requests.decide(sessionId, requestId, user.getAccountId(), request);
    }
}
