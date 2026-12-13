package com.meetingrooms.dto;

import java.time.Instant;

/**
 * Input for BookingService.book(). A command object, never stored.
 * Field validation happens in the service so callers get a ValidationException
 * rather than a NullPointerException.
 */
public record BookingRequest(String roomId,
                             String organizerId,
                             int attendees,
                             Instant start,
                             Instant end) {
}
