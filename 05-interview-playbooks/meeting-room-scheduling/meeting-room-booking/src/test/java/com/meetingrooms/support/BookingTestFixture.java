package com.meetingrooms.support;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.repository.InMemoryBookingRepository;
import com.meetingrooms.repository.InMemoryResourceRepository;
import com.meetingrooms.service.AdminService;
import com.meetingrooms.service.AdminServiceImpl;
import com.meetingrooms.service.BookingService;
import com.meetingrooms.service.BookingServiceImpl;
import org.junit.jupiter.api.BeforeEach;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Shared wiring for service-level tests.
 *
 * <p>"Now" is fixed at 08:00 on 2026-12-14 (UTC). Times in tests are written as "HH:mm" on that day.
 * Default setup: one building, floor 1, one room (capacity 6, PROJECTOR), employees Alice and Bob.
 */
public abstract class BookingTestFixture {

    protected static final String DAY = "2026-12-14";

    protected MutableClock clock;
    protected InMemoryBookingRepository bookingRepo;
    protected InMemoryResourceRepository resources;
    protected AdminService admin;
    protected BookingService service;

    protected Building building;
    protected Floor floor;
    protected String roomId;
    protected String alice;
    protected String bob;

    /** Instant for "HH:mm" on the test day. */
    protected static Instant t(String hhmm) {
        return Instant.parse(DAY + "T" + hhmm + ":00Z");
    }

    @BeforeEach
    protected void setUpFixture() {
        clock = new MutableClock(t("08:00"));
        bookingRepo = new InMemoryBookingRepository();
        resources = new InMemoryResourceRepository();
        admin = new AdminServiceImpl(resources, bookingRepo);
        service = new BookingServiceImpl(bookingRepo, resources, clock);

        building = admin.addBuilding("1 Main Street");
        floor = admin.addFloor(building.getBuildingId(), 1);
        roomId = admin.addRoom(floor.getFloorId(), 6, Set.of(Amenity.PROJECTOR)).getRoomId();
        alice = admin.addEmployee("Alice", Role.EMPLOYEE).getEmployeeId();
        bob = admin.addEmployee("Bob", Role.EMPLOYEE).getEmployeeId();
    }

    /** Request for the default room. */
    protected BookingRequest req(String organizer, String start, String end, int attendees) {
        return req(roomId, organizer, start, end, attendees);
    }

    protected BookingRequest req(String room, String organizer, String start, String end, int attendees) {
        return new BookingRequest(room, organizer, attendees, t(start), t(end));
    }

    /** Checks invariant I1 directly: no two stored CONFIRMED bookings of a room overlap. */
    protected void assertNoOverlaps(String room) {
        List<Booking> confirmed = bookingRepo.findByRoom(room, Instant.EPOCH);
        for (int i = 0; i < confirmed.size(); i++) {
            for (int j = i + 1; j < confirmed.size(); j++) {
                Booking a = confirmed.get(i);
                Booking b = confirmed.get(j);
                assertFalse(a.overlaps(b.getStart(), b.getEnd()), "overlap: " + a + " and " + b);
            }
        }
    }
}
