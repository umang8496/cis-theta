package com.meetingrooms.exception;

/** Input breaks a rule: bad time window, bad capacity, duplicate floor, invalid state change. */
public class ValidationException extends BookingException {
    private static final long serialVersionUID = 1L;

    public ValidationException(String message) {
        super(message);
    }
}
