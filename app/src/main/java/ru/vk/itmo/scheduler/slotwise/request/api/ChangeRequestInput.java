package ru.vk.itmo.scheduler.slotwise.request.api;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public record ChangeRequestInput(
        @Positive Long eventId,
        Instant startsAt,
        Instant endsAt,
        @NotBlank @Size(max = 2000) String reason) {

    @JsonIgnore
    @AssertTrue(message = "Specify either eventId or an increasing startsAt and endsAt range")
    public boolean isTargetValid() {
        return eventId != null ? startsAt == null && endsAt == null
                : startsAt != null && endsAt != null && startsAt.isBefore(endsAt);
    }
}
