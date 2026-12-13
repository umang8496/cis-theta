package com.meetingrooms;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.UnauthorizedException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.BookingStatus;
import com.meetingrooms.support.BookingTestFixture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BookingService.cancel(): organizer only (A2, I5), before start (A7), exactly once (I4). */
class CancelTest extends BookingTestFixture {

    @Test
    void organizerCancelsAndSlotIsFreed() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        service.cancel(b.getBookingId(), alice);

        assertEquals(BookingStatus.CANCELLED, b.getStatus());
        assertNotNull(service.book(req(bob, "10:00", "11:00", 2)));    // rebookable
    }

    @Test
    void nonOrganizerCannotCancel() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        assertThrows(UnauthorizedException.class, () -> service.cancel(b.getBookingId(), bob));
        assertEquals(BookingStatus.CONFIRMED, b.getStatus());
    }

    @Test
    void nullRequesterCannotCancel() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        assertThrows(UnauthorizedException.class, () -> service.cancel(b.getBookingId(), null));
    }

    @Test
    void unknownBookingIsNotFound() {
        assertThrows(NotFoundException.class, () -> service.cancel("no-such-booking", alice));
    }

    @Test
    void secondCancelIsRejected() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        service.cancel(b.getBookingId(), alice);
        assertThrows(ValidationException.class, () -> service.cancel(b.getBookingId(), alice));
    }

    @Test
    void cannotCancelMeetingInProgress() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        clock.setInstant(t("10:30"));
        assertThrows(ValidationException.class, () -> service.cancel(b.getBookingId(), alice));
        assertEquals(BookingStatus.CONFIRMED, b.getStatus());
    }

    @Test
    void cannotCancelAtExactStartTime() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        clock.setInstant(t("10:00"));
        assertThrows(ValidationException.class, () -> service.cancel(b.getBookingId(), alice));
    }

    @Test
    void canCancelOneMinuteBeforeStart() {
        Booking b = service.book(req(alice, "10:00", "11:00", 2));
        clock.setInstant(t("09:59"));
        service.cancel(b.getBookingId(), alice);
        assertEquals(BookingStatus.CANCELLED, b.getStatus());
    }

    /** Service-level regression: a stale cancel after rebooking must not reopen the slot. */
    @Test
    void staleCancelDoesNotReopenRebookedSlot() {
        Booking first = service.book(req(alice, "10:00", "11:00", 2));
        service.cancel(first.getBookingId(), alice);
        Booking second = service.book(req(bob, "10:00", "11:00", 2));

        assertThrows(ValidationException.class, () -> service.cancel(first.getBookingId(), alice));
        assertEquals(BookingStatus.CONFIRMED, second.getStatus());
        assertTrue(admin.getBookingsForRoom(roomId, t("00:00")).contains(second));
        assertThrows(com.meetingrooms.exception.RoomUnavailableException.class,
                () -> service.book(req(alice, "10:00", "11:00", 2)));
    }
}
