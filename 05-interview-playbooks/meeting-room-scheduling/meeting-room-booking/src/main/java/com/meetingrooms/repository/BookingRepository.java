package com.meetingrooms.repository;

import com.meetingrooms.model.Booking;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Single source of truth for bookings.
 *
 * <p>The repository owns the double-booking invariant (I1): the only way to store
 * a booking is {@link #addIfNoConflict}, which checks and inserts atomically.
 */
public interface BookingRepository {

    /**
     * Atomically: if no CONFIRMED booking of the same room overlaps {@code booking},
     * store it and return true; otherwise store nothing and return false.
     */
    boolean addIfNoConflict(Booking booking);

    /** True if no CONFIRMED booking of the room overlaps [start, end). Advisory only. */
    boolean isFree(String roomId, Instant start, Instant end);

    Optional<Booking> findById(String bookingId);

    /**
     * Cancels a CONFIRMED booking and frees its slot.
     *
     * @return true if this call cancelled it; false if it was already cancelled
     * @throws com.meetingrooms.exception.NotFoundException if the booking does not exist
     */
    boolean cancel(String bookingId);

    /** CONFIRMED bookings of the room that end after {@code from}, ordered by start. */
    List<Booking> findByRoom(String roomId, Instant from);

    /** CONFIRMED bookings organized by the employee that end after {@code from}, ordered by start. */
    List<Booking> findByOrganizer(String employeeId, Instant from);
}
