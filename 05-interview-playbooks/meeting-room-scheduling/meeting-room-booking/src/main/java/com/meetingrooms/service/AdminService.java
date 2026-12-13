package com.meetingrooms.service;

import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.model.Room;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Set-up of the resource hierarchy and employees, operational toggles, and
 * read-only booking views (assumption A3).
 *
 * <p>Failures are reported with subclasses of BookingException.
 */
public interface AdminService {

    /** @throws com.meetingrooms.exception.ValidationException blank address */
    Building addBuilding(String address);

    /**
     * @throws com.meetingrooms.exception.NotFoundException   unknown building
     * @throws com.meetingrooms.exception.ValidationException floor number already exists in the building
     */
    Floor addFloor(String buildingId, int number);

    /**
     * @throws com.meetingrooms.exception.NotFoundException   unknown floor
     * @throws com.meetingrooms.exception.ValidationException capacity <= 0
     */
    Room addRoom(String floorId, int capacity, Set<Amenity> amenities);

    /** @throws com.meetingrooms.exception.ValidationException blank name or null role */
    Employee addEmployee(String name, Role role);

    /** @throws com.meetingrooms.exception.NotFoundException unknown building */
    void setBuildingOperational(String buildingId, boolean operational);

    /** @throws com.meetingrooms.exception.NotFoundException unknown floor */
    void setFloorOperational(String floorId, boolean operational);

    /** @throws com.meetingrooms.exception.NotFoundException unknown room */
    void setRoomOperational(String roomId, boolean operational);

    /**
     * CONFIRMED bookings of the room that end after {@code from}, ordered by start.
     * @throws com.meetingrooms.exception.NotFoundException unknown room
     */
    List<Booking> getBookingsForRoom(String roomId, Instant from);

    /**
     * CONFIRMED bookings organized by the employee that end after {@code from}, ordered by start.
     * @throws com.meetingrooms.exception.NotFoundException unknown employee
     */
    List<Booking> getBookingsForEmployee(String employeeId, Instant from);
}
