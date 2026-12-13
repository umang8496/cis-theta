package com.meetingrooms.model;

import java.time.Instant;
import java.util.Objects;

/**
 * A reservation of one room by one organizer for a half-open interval [start, end).
 *
 * <p>All fields except {@code status} are final, so a booking can be read safely
 * from any thread. {@code status} is volatile and only ever changes
 * CONFIRMED -> CANCELLED, under the room's lock (see InMemoryBookingRepository).
 */
public final class Booking {
    private final String bookingId;
    private final String roomId;
    private final String organizerId;
    private final int attendees;
    private final Instant start;   // inclusive
    private final Instant end;     // exclusive
    private volatile BookingStatus status = BookingStatus.CONFIRMED;

    public Booking(String bookingId, String roomId, String organizerId,
                   int attendees, Instant start, Instant end) {
        this.bookingId = Objects.requireNonNull(bookingId);
        this.roomId = Objects.requireNonNull(roomId);
        this.organizerId = Objects.requireNonNull(organizerId);
        this.attendees = attendees;
        this.start = Objects.requireNonNull(start);
        this.end = Objects.requireNonNull(end);
    }

    /**
     * The single definition of a conflict (assumption A4).
     *
     * <p>Two half-open intervals [s1, e1) and [s2, e2) do NOT overlap when one
     * ends at or before the other starts: {@code e1 <= s2 || e2 <= s1}.
     * Negating that (De Morgan) gives the overlap condition:
     * {@code s2 < e1 && s1 < e2}.
     *
     * <p>Back-to-back meetings (one ends at T, the next starts at T) do not overlap.
     */
    public boolean overlaps(Instant otherStart, Instant otherEnd) {
        return otherStart.isBefore(end) && start.isBefore(otherEnd);
    }

    public String getBookingId()     { return bookingId; }
    public String getRoomId()        { return roomId; }
    public String getOrganizerId()   { return organizerId; }
    public int getAttendees()        { return attendees; }
    public Instant getStart()        { return start; }
    public Instant getEnd()          { return end; }
    public BookingStatus getStatus() { return status; }

    /**
     * Public only because the repository lives in another package. Must be called
     * only from BookingRepository.cancel, while holding the room's lock (invariant I4).
     */
    public void markCancelled() { this.status = BookingStatus.CANCELLED; }

    @Override
    public String toString() {
        return "Booking[" + bookingId + ", room=" + roomId + ", " + start + " -> " + end + ", " + status + "]";
    }
}
