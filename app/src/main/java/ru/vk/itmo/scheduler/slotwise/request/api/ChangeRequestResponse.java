package ru.vk.itmo.scheduler.slotwise.request.api;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import ru.vk.itmo.scheduler.slotwise.request.ChangeRequestStatus;

import java.time.Instant;

public record ChangeRequestResponse(long id, long sessionId, long requesterId, @NotNull String requesterName,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) Long eventId,
                                    @NotNull String reason, @NotNull ChangeRequestStatus status,
                                    @NotNull ChangeRequestPreview period,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) String decisionComment,
                                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) Instant decidedAt,
                                    @NotNull Instant createdAt, long version) {
}
