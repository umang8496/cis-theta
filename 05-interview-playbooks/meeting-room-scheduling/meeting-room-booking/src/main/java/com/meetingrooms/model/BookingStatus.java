package com.meetingrooms.model;

/**
 * Persisted lifecycle of a booking.
 *
 * <p>Only two states are stored. "Ongoing" and "completed" depend on the clock,
 * so they are derived from start/end and the current time, never stored.
 *
 * <p>Allowed transition: CONFIRMED -> CANCELLED, exactly once (invariant I4).
 */
public enum BookingStatus {
    CONFIRMED,
    CANCELLED
}
