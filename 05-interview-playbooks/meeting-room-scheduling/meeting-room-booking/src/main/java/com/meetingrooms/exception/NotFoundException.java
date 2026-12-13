package com.meetingrooms.exception;

/** A referenced building, floor, room, employee or booking does not exist. */
public class NotFoundException extends BookingException {
    private static final long serialVersionUID = 1L;

    public NotFoundException(String what, String id) {
        super(what + " not found: " + id);
    }
}
