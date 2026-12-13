package com.meetingrooms;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.RoomUnavailableException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** BookingService.book(): happy path, conflicts, validation (A6), references (I3), operational cascade (I6). */
class BookTest extends BookingTestFixture {

    // ----- happy path and conflicts -----

    @Test
    void booksFreeRoom() {
        Booking b = service.book(req(alice, "10:00", "11:00", 4));

        assertNotNull(b.getBookingId());
        assertEquals(roomId, b.getRoomId());
        assertEquals(alice, b.getOrganizerId());
        assertEquals(4, b.getAttendees());
        assertEquals(BookingStatus.CONFIRMED, b.getStatus());
    }

    @Test
    void rejectsOverlappingBooking() {
        service.book(req(alice, "10:00", "11:00", 4));
        RoomUnavailableException e = assertThrows(RoomUnavailableException.class,
                () -> service.book(req(bob, "10:30", "11:30", 2)));
        assertNotNull(e.getMessage());
    }

    @Test
    void allowsBackToBackBookings() {
        service.book(req(alice, "10:00", "11:00", 4));
        assertNotNull(service.book(req(bob, "11:00", "12:00", 2)));
        assertNotNull(service.book(req(bob, "09:00", "10:00", 2)));
    }

    @Test
    void sameSlotInDifferentRoomsIsAllowed() {
        String other = admin.addRoom(floor.getFloorId(), 4, Set.of()).getRoomId();
        service.book(req(alice, "10:00", "11:00", 4));
        assertNotNull(service.book(req(other, bob, "10:00", "11:00", 2)));
    }

    // ----- validation (A6) -----

    @Test void rejectsStartEqualToEnd()   { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "10:00", 2))); }
    @Test void rejectsStartAfterEnd()     { assertThrows(ValidationException.class, () -> service.book(req(alice, "11:00", "10:00", 2))); }
    @Test void rejectsStartInThePast()    { assertThrows(ValidationException.class, () -> service.book(req(alice, "07:00", "09:00", 2))); }
    @Test void rejectsZeroAttendees()     { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", 0))); }
    @Test void rejectsNegativeAttendees() { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", -1))); }
    @Test void rejectsOverCapacity()      { assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", 7))); }
    @Test void acceptsExactCapacity()     { assertNotNull(service.book(req(alice, "10:00", "11:00", 6))); }
    @Test void acceptsStartExactlyNow()   { assertNotNull(service.book(req(alice, "08:00", "09:00", 2))); }

    @Test
    void rejectsMissingFields() {
        assertThrows(ValidationException.class, () -> service.book(null));
        assertThrows(ValidationException.class,
                () -> service.book(new BookingRequest(null, alice, 2, t("10:00"), t("11:00"))));
        assertThrows(ValidationException.class,
                () -> service.book(new BookingRequest(roomId, null, 2, t("10:00"), t("11:00"))));
        assertThrows(ValidationException.class,
                () -> service.book(new BookingRequest(roomId, alice, 2, null, t("11:00"))));
    }

    // ----- references (I3) -----

    @Test void rejectsUnknownRoom()      { assertThrows(NotFoundException.class, () -> service.book(req("R-404", alice, "10:00", "11:00", 2))); }
    @Test void rejectsUnknownOrganizer() { assertThrows(NotFoundException.class, () -> service.book(req("E-404", "10:00", "11:00", 2))); }

    // ----- operational cascade (I6) -----

    @Test
    void nonOperationalRoomCannotBeBooked() {
        admin.setRoomOperational(roomId, false);
        assertThrows(RoomUnavailableException.class, () -> service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void nonOperationalFloorBlocksItsRooms() {
        admin.setFloorOperational(floor.getFloorId(), false);
        assertThrows(RoomUnavailableException.class, () -> service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void nonOperationalBuildingBlocksItsRooms() {
        admin.setBuildingOperational(building.getBuildingId(), false);
        assertThrows(RoomUnavailableException.class, () -> service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void reEnablingRestoresBookability() {
        admin.setBuildingOperational(building.getBuildingId(), false);
        admin.setBuildingOperational(building.getBuildingId(), true);
        assertNotNull(service.book(req(alice, "10:00", "11:00", 2)));
    }

    @Test
    void failedBookingStoresNothing() {
        assertThrows(ValidationException.class, () -> service.book(req(alice, "10:00", "11:00", 7)));
        assertEquals(0, admin.getBookingsForRoom(roomId, t("00:00")).size());
        assertEquals(0, admin.getBookingsForEmployee(alice, t("00:00")).size());
    }
}
