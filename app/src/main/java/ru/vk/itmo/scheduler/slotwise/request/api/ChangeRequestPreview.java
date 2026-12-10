package ru.vk.itmo.scheduler.slotwise.request.api;

import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;

public record ChangeRequestPreview(@NotNull Instant startsAt, @NotNull Instant endsAt,
                                   @NotNull List<AffectedEvent> affectedEvents) {
    public record AffectedEvent(long eventId, @NotNull String title, @NotNull Instant startsAt, @NotNull Instant endsAt) {
    }
}
