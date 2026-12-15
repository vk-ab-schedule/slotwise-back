package ru.vk.itmo.scheduler.slotwise.request.api;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;

public record ChangeRequestPreview(@NotNull Instant startsAt, @NotNull Instant endsAt,
                                   @NotNull List<AffectedEvent> affectedEvents) {
    @Schema(name = "PublishedChangeRequestPreview")
    public record Published(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) long publishedVariantId,
                            @NotNull Instant startsAt, @NotNull Instant endsAt,
                            @NotNull List<AffectedEvent> affectedEvents) {
    }

    public record AffectedEvent(long eventId, @NotNull String title, @NotNull Instant startsAt, @NotNull Instant endsAt) {
    }
}
