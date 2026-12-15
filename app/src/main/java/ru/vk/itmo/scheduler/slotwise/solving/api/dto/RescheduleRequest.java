package ru.vk.itmo.scheduler.slotwise.solving.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import ru.vk.itmo.scheduler.slotwise.solving.SolverAlgorithm;

import java.util.List;

public record RescheduleRequest(
        @NotNull @PositiveOrZero Long expectedInputVersion,
        @NotNull RescheduleMode mode,
        @NotNull SolverAlgorithm algorithm,
        @NotNull @Min(1) @Max(300) Integer timeLimitSeconds,
        @NotNull @Schema(description = "Explicit signed seed; negative values are valid") Long seed,
        @Schema(description = "Optional additional event IDs to reschedule besides automatically detected affected events")
        List<@NotNull @Min(1) Long> eventIds,
        @Schema(description = "In MIN_CHANGES mode, pin baseline assignments on days that have no affected events")
        Boolean freezeUnaffectedDays) {
    public RescheduleRequest {
        eventIds = eventIds == null ? List.of() : List.copyOf(eventIds);
        freezeUnaffectedDays = Boolean.TRUE.equals(freezeUnaffectedDays);
    }
}
