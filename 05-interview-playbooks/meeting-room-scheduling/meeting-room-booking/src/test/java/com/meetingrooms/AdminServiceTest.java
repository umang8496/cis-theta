package com.meetingrooms;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.model.Room;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AdminService: set-up validation, uniqueness (I8), and read-only views (A3). */
class AdminServiceTest extends BookingTestFixture {

    // ----- set-up -----

    @Test
    void buildsHierarchy() {
        Building b = admin.addBuilding("9 Park Lane");
        Floor f = admin.addFloor(b.getBuildingId(), 3);
        Room r = admin.addRoom(f.getFloorId(), 10, Set.of(Amenity.TV));

        assertEquals(List.of(f), b.getFloors());
        assertEquals(List.of(r), f.getRooms());
        assertEquals(b.getBuildingId(), f.getBuildingId());
        assertEquals(Set.of(Amenity.TV), r.getAmenities());
        assertTrue(r.isOperational());
    }

    @Test
    void generatedIdsAreUnique() {
        String a = admin.addEmployee("Carol", Role.ADMIN).getEmployeeId();
        String b = admin.addEmployee("Dave", Role.EMPLOYEE).getEmployeeId();
        assertTrue(!a.equals(b));
    }

    @Test void rejectsBlankAddress()   { assertThrows(ValidationException.class, () -> admin.addBuilding("  ")); }
    @Test void rejectsZeroCapacity()   { assertThrows(ValidationException.class, () -> admin.addRoom(floor.getFloorId(), 0, Set.of())); }
    @Test void rejectsBlankName()      { assertThrows(ValidationException.class, () -> admin.addEmployee("", Role.EMPLOYEE)); }
    @Test void rejectsNullRole()       { assertThrows(ValidationException.class, () -> admin.addEmployee("Eve", null)); }
    @Test void nullAmenitiesMeansNone() { assertEquals(Set.of(), admin.addRoom(floor.getFloorId(), 2, null).getAmenities()); }

    @Test
    void floorNumberIsUniquePerBuilding() {
        assertThrows(ValidationException.class, () -> admin.addFloor(building.getBuildingId(), 1));
        Building other = admin.addBuilding("2 Side Street");
        assertNotNull(admin.addFloor(other.getBuildingId(), 1));     // same number, other building: fine
    }

    @Test
    void unknownParentsAreNotFound() {
        assertThrows(NotFoundException.class, () -> admin.addFloor("B-404", 1));
        assertThrows(NotFoundException.class, () -> admin.addRoom("F-404", 4, Set.of()));
        assertThrows(NotFoundException.class, () -> admin.setBuildingOperational("B-404", false));
        assertThrows(NotFoundException.class, () -> admin.setFloorOperational("F-404", false));
        assertThrows(NotFoundException.class, () -> admin.setRoomOperational("R-404", false));
    }

    // ----- views -----

    @Test
    void viewsExcludeCancelledAndEndedBookings() {
        Booking keep = service.book(req(alice, "10:00", "11:00", 2));
        Booking cancelled = service.book(req(alice, "12:00", "13:00", 2));
        service.cancel(cancelled.getBookingId(), alice);

        assertEquals(List.of(keep), admin.getBookingsForRoom(roomId, t("08:00")));
        assertEquals(List.of(keep), admin.getBookingsForEmployee(alice, t("08:00")));
        assertEquals(List.of(), admin.getBookingsForRoom(roomId, t("11:00")));   // ended exactly at 11:00
    }

    @Test
    void bookingInProgressIsIncludedFromMidMeeting() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        assertEquals(List.of(b), admin.getBookingsForRoom(roomId, t("10:30")));
    }

    @Test
    void employeeViewSpansRoomsAndIsOrderedByStart() {
        String other = admin.addRoom(floor.getFloorId(), 4, Set.of()).getRoomId();
        Booking late = service.book(req(roomId, alice, "15:00", "16:00", 2));
        Booking early = service.book(req(other, alice, "09:00", "10:00", 2));
        service.book(req(bob, "11:00", "12:00", 2));                             // Bob's, not Alice's

        assertEquals(List.of(early, late), admin.getBookingsForEmployee(alice, t("08:00")));
    }

    @Test
    void roomViewIsOrderedByStart() {
        Booking second = service.book(req(alice, "14:00", "15:00", 2));
        Booking first = service.book(req(bob, "09:00", "10:00", 2));
        assertEquals(List.of(first, second), admin.getBookingsForRoom(roomId, t("08:00")));
    }

    @Test
    void viewsOfUnknownTargetsAreNotFound() {
        assertThrows(NotFoundException.class, () -> admin.getBookingsForRoom("R-404", t("08:00")));
        assertThrows(NotFoundException.class, () -> admin.getBookingsForEmployee("E-404", t("08:00")));
        assertThrows(ValidationException.class, () -> admin.getBookingsForRoom(roomId, null));
    }

    @Test
    void employeeWithNoBookingsHasEmptyView() {
        assertEquals(List.of(), admin.getBookingsForEmployee(bob, t("08:00")));
    }
}
