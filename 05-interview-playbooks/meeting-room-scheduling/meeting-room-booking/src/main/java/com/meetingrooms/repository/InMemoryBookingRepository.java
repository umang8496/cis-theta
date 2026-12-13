package com.meetingrooms.repository;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * In-memory booking store.
 *
 * <h2>Data layout</h2>
 * <pre>
 *   byId       : bookingId  -> Booking                    (source of truth, all statuses)
 *   byRoom     : roomId     -> TreeMap(start -> Booking)  (room schedule, CONFIRMED only)
 *   byEmployee : employeeId -> [bookingId]                (index, all statuses)
 *   roomLocks  : roomId     -> ReentrantLock
 * </pre>
 *
 * <h2>Invariants</h2>
 * <ul>
 *   <li><b>I1 No double booking.</b> No two CONFIRMED bookings of one room overlap.</li>
 *   <li><b>I2 Schedule = confirmed set.</b> A room's schedule holds exactly the room's
 *       CONFIRMED bookings. Because of I1 these never overlap, so ordering them by
 *       start also orders them by end, and start keys are unique.</li>
 *   <li><b>I4 One-way status.</b> CONFIRMED -> CANCELLED happens at most once.</li>
 *   <li><b>I7 Index consistency.</b> byId, byRoom and byEmployee change together.</li>
 * </ul>
 *
 * <h2>How they are enforced</h2>
 * Every read or write of a room's schedule happens while holding that room's lock.
 * The conflict check and the insert are done under the same lock acquisition, so
 * there is no window in which two threads can both see the slot as free
 * (no check-then-act race). Different rooms use different locks, so bookings of
 * different rooms never wait for each other.
 */
public class InMemoryBookingRepository implements BookingRepository {

    private final Map<String, Booking> byId = new ConcurrentHashMap<>();
    private final Map<String, TreeMap<Instant, Booking>> byRoom = new ConcurrentHashMap<>();
    // An employee can book two different rooms at the same moment; those writes run
    // under DIFFERENT room locks, so the list itself must be thread-safe.
    private final Map<String, List<String>> byEmployee = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> roomLocks = new ConcurrentHashMap<>();

    /** computeIfAbsent is atomic on ConcurrentHashMap: every thread gets the same lock per room. */
    private ReentrantLock lockFor(String roomId) {
        return roomLocks.computeIfAbsent(roomId, id -> new ReentrantLock());
    }

    @Override
    public boolean addIfNoConflict(Booking booking) {
        ReentrantLock lock = lockFor(booking.getRoomId());
        lock.lock();
        try {
            TreeMap<Instant, Booking> schedule =
                    byRoom.computeIfAbsent(booking.getRoomId(), id -> new TreeMap<>());

            // Check (I1) ...
            if (hasConflict(schedule, booking.getStart(), booking.getEnd())) {
                return false;
            }
            // ... and insert under the SAME lock acquisition, updating all indexes (I7).
            schedule.put(booking.getStart(), booking);
            byId.put(booking.getBookingId(), booking);
            byEmployee.computeIfAbsent(booking.getOrganizerId(), id -> new CopyOnWriteArrayList<>())
                      .add(booking.getBookingId());
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isFree(String roomId, Instant start, Instant end) {
        ReentrantLock lock = lockFor(roomId);
        lock.lock();   // TreeMap is not thread-safe; even reads need the lock
        try {
            TreeMap<Instant, Booking> schedule = byRoom.get(roomId);
            return schedule == null || !hasConflict(schedule, start, end);
        } finally {
            lock.unlock();
        }
    }

    /**
     * O(log n) conflict check. Caller must hold the room's lock.
     *
     * <p>Because the schedule's bookings never overlap each other (I1, I2), only two
     * of them can possibly overlap the new interval [start, end):
     * <ol>
     *   <li><b>floor</b>: the latest booking starting at or before {@code start}.
     *       Any earlier booking ends no later than this one starts, so if this one
     *       does not reach past {@code start}, none of the earlier ones do.</li>
     *   <li><b>ceiling</b>: the earliest booking starting at or after {@code start}.
     *       Any later booking starts no earlier than this one, so if this one starts
     *       at or after {@code end}, all later ones do too.</li>
     * </ol>
     */
    private boolean hasConflict(TreeMap<Instant, Booking> schedule, Instant start, Instant end) {
        Map.Entry<Instant, Booking> floor = schedule.floorEntry(start);
        if (floor != null && floor.getValue().overlaps(start, end)) {
            return true;
        }
        Map.Entry<Instant, Booking> ceiling = schedule.ceilingEntry(start);
        return ceiling != null && ceiling.getValue().overlaps(start, end);
    }

    @Override
    public Optional<Booking> findById(String bookingId) {
        return Optional.ofNullable(byId.get(bookingId));
    }

    @Override
    public boolean cancel(String bookingId) {
        Booking booking = byId.get(bookingId);
        if (booking == null) {
            throw new NotFoundException("booking", bookingId);
        }
        ReentrantLock lock = lockFor(booking.getRoomId());
        lock.lock();
        try {
            // I4 (primary guard): a second (duplicate, retried or concurrent) cancel is a
            // no-op. Without this check, a stale cancel would reach the removal below
            // after a NEW booking had taken the same start key.
            if (booking.getStatus() == BookingStatus.CANCELLED) {
                return false;
            }
            booking.markCancelled();
            // I2 (defence in depth): remove(key, value), not remove(key). It removes the
            // entry only if it still maps to THIS booking, so even if the guard above
            // were ever bypassed, a newer booking with the same start would never be evicted.
            byRoom.get(booking.getRoomId()).remove(booking.getStart(), booking);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Booking> findByRoom(String roomId, Instant from) {
        ReentrantLock lock = lockFor(roomId);
        lock.lock();
        try {
            TreeMap<Instant, Booking> schedule = byRoom.get(roomId);
            if (schedule == null) {
                return List.of();
            }
            // Schedule is already ordered by start; copy out while holding the lock.
            return schedule.values().stream()
                           .filter(b -> b.getEnd().isAfter(from))
                           .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Booking> findByOrganizer(String employeeId, Instant from) {
        // No room lock needed: Booking fields are final and status is volatile,
        // and the index list is copy-on-write.
        return byEmployee.getOrDefault(employeeId, List.of()).stream()
                         .map(byId::get)
                         .filter(b -> b.getStatus() == BookingStatus.CONFIRMED)
                         .filter(b -> b.getEnd().isAfter(from))
                         .sorted(Comparator.comparing(Booking::getStart))
                         .toList();
    }
}
