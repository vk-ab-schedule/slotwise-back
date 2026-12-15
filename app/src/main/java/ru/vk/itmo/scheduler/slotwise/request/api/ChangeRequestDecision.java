package ru.vk.itmo.scheduler.slotwise.request.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

public record ChangeRequestDecision(
        @NotNull @PositiveOrZero Long expectedVersion,
        @NotNull Decision status,
        @NotBlank @Size(max = 2000) String comment) {

    public enum Decision {
        ACCEPTED,
        REJECTED
    }
}
