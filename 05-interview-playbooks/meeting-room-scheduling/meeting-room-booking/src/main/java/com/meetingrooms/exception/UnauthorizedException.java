package com.meetingrooms.exception;

/** The caller is not allowed to perform the action (e.g. cancelling someone else's booking). */
public class UnauthorizedException extends BookingException {
    private static final long serialVersionUID = 1L;

    public UnauthorizedException(String message) {
        super(message);
    }
}
