package com.meetingrooms.service;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.dto.SearchCriteria;
import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.RoomUnavailableException;
import com.meetingrooms.exception.UnauthorizedException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Room;
import com.meetingrooms.repository.BookingRepository;
import com.meetingrooms.repository.ResourceRepository;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class BookingServiceImpl implements BookingService {

    private final BookingRepository bookings;
    private final ResourceRepository resources;

    /** Injected so "now" is controllable in tests (start-in-past, cancel-after-start). */
    private final Clock clock;

    public BookingServiceImpl(BookingRepository bookings, ResourceRepository resources, Clock clock) {
        this.bookings = bookings;
        this.resources = resources;
        this.clock = clock;
    }

    @Override
    public List<Room> search(SearchCriteria criteria) {
        if (criteria == null) {
            throw new ValidationException("criteria is required");
        }
        validateWindow(criteria.start(), criteria.end(), criteria.attendees());

        String buildingId = criteria.buildingId();
        if (buildingId != null && resources.findBuilding(buildingId).isEmpty()) {
            // An unknown building is a caller error; an empty list would hide a typo.
            throw new NotFoundException("building", buildingId);
        }

        return resources.allRooms().stream()
                // Cheap, lock-free filters first ...
                .filter(r -> r.getCapacity() >= criteria.attendees())
                .filter(r -> r.getAmenities().containsAll(criteria.amenities()))
                .filter(r -> buildingId == null || buildingId.equals(buildingIdOf(r)))
                .filter(this::isBookable)
                // ... the availability check takes the room lock, so it runs last.
                .filter(r -> bookings.isFree(r.getRoomId(), criteria.start(), criteria.end()))
                // Best fit: the smallest room that fits, so big rooms stay free for big meetings.
                // Room ID breaks ties so the order is deterministic.
                .sorted(Comparator.comparingInt(Room::getCapacity).thenComparing(Room::getRoomId))
                .toList();
    }

    @Override
    public Booking book(BookingRequest request) {
        // 1. Validate input before taking any lock (keeps the locked section short).
        if (request == null) {
            throw new ValidationException("request is required");
        }
        if (request.roomId() == null || request.organizerId() == null) {
            throw new ValidationException("roomId and organizerId are required");
        }
        validateWindow(request.start(), request.end(), request.attendees());

        // 2. Resolve references (I3: every booking has exactly one existing organizer).
        Room room = resources.findRoom(request.roomId())
                .orElseThrow(() -> new NotFoundException("room", request.roomId()));
        resources.findEmployee(request.organizerId())
                .orElseThrow(() -> new NotFoundException("employee", request.organizerId()));

        // 3. Business rules that do not depend on other bookings.
        if (!isBookable(room)) {
            throw new RoomUnavailableException("room " + room.getRoomId() + " is not operational");
        }
        if (request.attendees() > room.getCapacity()) {
            throw new ValidationException("attendees (" + request.attendees()
                    + ") exceed room capacity (" + room.getCapacity() + ")");
        }

        // 4. Atomic check-and-insert (I1). The repository holds the room lock for both steps.
        Booking booking = new Booking(UUID.randomUUID().toString(), room.getRoomId(),
                request.organizerId(), request.attendees(), request.start(), request.end());
        if (!bookings.addIfNoConflict(booking)) {
            throw new RoomUnavailableException("room " + room.getRoomId()
                    + " is already booked between " + request.start() + " and " + request.end());
        }
        return booking;
    }

    @Override
    public void cancel(String bookingId, String requesterId) {
        Booking booking = bookings.findById(bookingId)
                .orElseThrow(() -> new NotFoundException("booking", bookingId));

        // I5 / A2: only the organizer may cancel.
        if (!booking.getOrganizerId().equals(requesterId)) {
            throw new UnauthorizedException("only the organizer can cancel booking " + bookingId);
        }
        // A7: a meeting that has started (or ended) cannot be cancelled.
        if (!booking.getStart().isAfter(clock.instant())) {
            throw new ValidationException("booking " + bookingId + " has already started");
        }
        // I4: the repository decides atomically whether this call performed the cancel.
        if (!bookings.cancel(bookingId)) {
            throw new ValidationException("booking " + bookingId + " is already cancelled");
        }
    }

    // ----- helpers -----

    /** Shared by search and book: A6 validation rules. */
    private void validateWindow(Instant start, Instant end, int attendees) {
        if (start == null || end == null) {
            throw new ValidationException("start and end are required");
        }
        if (!start.isBefore(end)) {
            throw new ValidationException("start must be before end");
        }
        if (start.isBefore(clock.instant())) {
            throw new ValidationException("start must not be in the past");
        }
        if (attendees <= 0) {
            throw new ValidationException("attendees must be positive");
        }
    }

    /**
     * I6: a room is bookable only if the room, its floor and its building are all
     * operational. Computed on every read instead of being copied down to rooms.
     */
    private boolean isBookable(Room room) {
        if (!room.isOperational()) {
            return false;
        }
        Optional<Floor> floor = resources.findFloor(room.getFloorId());
        if (floor.isEmpty() || !floor.get().isOperational()) {
            return false;
        }
        return resources.findBuilding(floor.get().getBuildingId())
                        .map(Building::isOperational)
                        .orElse(false);
    }

    private String buildingIdOf(Room room) {
        return resources.findFloor(room.getFloorId()).map(Floor::getBuildingId).orElse(null);
    }
}
