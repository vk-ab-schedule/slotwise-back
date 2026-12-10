package ru.vk.itmo.scheduler.slotwise.request.api;

import jakarta.validation.constraints.NotNull;
import ru.vk.itmo.scheduler.slotwise.request.ChangeRequestStatus;

import java.time.Instant;

public record ChangeRequestResponse(long id, long sessionId, long requesterId, @NotNull String requesterName,
                                    Long eventId, @NotNull String reason, @NotNull ChangeRequestStatus status,
                                    @NotNull ChangeRequestPreview period, String decisionComment,
                                    Instant decidedAt, @NotNull Instant createdAt, long version) {
}
