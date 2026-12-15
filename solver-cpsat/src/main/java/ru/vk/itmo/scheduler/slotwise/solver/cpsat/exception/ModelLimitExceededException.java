package ru.vk.itmo.scheduler.slotwise.solver.cpsat.exception;

public class ModelLimitExceededException extends RuntimeException {
    public ModelLimitExceededException(String message) {
        super(message, null, false, false);
    }
}
