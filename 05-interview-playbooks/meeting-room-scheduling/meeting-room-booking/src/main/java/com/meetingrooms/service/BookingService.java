package com.meetingrooms.service;

import com.meetingrooms.dto.BookingRequest;
import com.meetingrooms.dto.SearchCriteria;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Room;

import java.util.List;

/** Employee-facing operations: search, book, cancel. */
public interface BookingService {

    /**
     * Rooms that are bookable and free for the whole window, smallest suitable room first.
     * Results are advisory: a room can be taken between search and book.
     *
     * @throws com.meetingrooms.exception.ValidationException invalid window or attendees
     * @throws com.meetingrooms.exception.NotFoundException   buildingId given but unknown
     */
    List<Room> search(SearchCriteria criteria);

    /**
     * Books the room if the slot is free, atomically.
     *
     * @throws com.meetingrooms.exception.ValidationException      invalid input or attendees over capacity
     * @throws com.meetingrooms.exception.NotFoundException        unknown room or organizer
     * @throws com.meetingrooms.exception.RoomUnavailableException slot taken, or room/floor/building non-operational
     */
    Booking book(BookingRequest request);

    /**
     * Cancels a booking. Only its organizer may cancel, and only before it starts.
     *
     * @throws com.meetingrooms.exception.NotFoundException     unknown booking
     * @throws com.meetingrooms.exception.UnauthorizedException requester is not the organizer
     * @throws com.meetingrooms.exception.ValidationException   already started, or already cancelled
     */
    void cancel(String bookingId, String requesterId);
}
