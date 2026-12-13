package com.meetingrooms.exception;

/** The room cannot be booked: the slot conflicts, or the room/floor/building is non-operational. */
public class RoomUnavailableException extends BookingException {
    private static final long serialVersionUID = 1L;

    public RoomUnavailableException(String message) {
        super(message);
    }
}
