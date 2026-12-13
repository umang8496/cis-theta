package com.meetingrooms.exception;

/**
 * Base type for every business failure in the system.
 *
 * <p>Unchecked, so service signatures stay clean. A caller (CLI, future API layer)
 * can catch this one type and map subclasses to responses.
 */
public abstract class BookingException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    protected BookingException(String message) {
        super(message);
    }
}
