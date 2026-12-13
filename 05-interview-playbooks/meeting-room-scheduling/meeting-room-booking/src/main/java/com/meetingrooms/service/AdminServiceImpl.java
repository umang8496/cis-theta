package com.meetingrooms.service;

import com.meetingrooms.exception.NotFoundException;
import com.meetingrooms.exception.ValidationException;
import com.meetingrooms.model.Amenity;
import com.meetingrooms.model.Booking;
import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Role;
import com.meetingrooms.model.Room;
import com.meetingrooms.repository.BookingRepository;
import com.meetingrooms.repository.ResourceRepository;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public class AdminServiceImpl implements AdminService {

    private final ResourceRepository resources;
    private final BookingRepository bookings;

    /** Readable, unique IDs such as "B-1", "F-2", "R-3". AtomicLong is thread-safe. */
    private final AtomicLong sequence = new AtomicLong();

    public AdminServiceImpl(ResourceRepository resources, BookingRepository bookings) {
        this.resources = resources;
        this.bookings = bookings;
    }

    private String nextId(String prefix) {
        return prefix + "-" + sequence.incrementAndGet();
    }

    @Override
    public Building addBuilding(String address) {
        if (isBlank(address)) {
            throw new ValidationException("address is required");
        }
        Building building = new Building(nextId("B"), address);
        resources.saveBuilding(building);
        return building;
    }

    @Override
    public Floor addFloor(String buildingId, int number) {
        Building building = building(buildingId);
        // I8: floor numbers are unique per building. Check-then-add must be atomic,
        // so two admins adding the same floor number concurrently cannot both succeed.
        synchronized (building) {
            boolean exists = building.getFloors().stream().anyMatch(f -> f.getNumber() == number);
            if (exists) {
                throw new ValidationException("floor " + number + " already exists in building " + buildingId);
            }
            Floor floor = new Floor(nextId("F"), buildingId, number);
            building.addFloor(floor);
            resources.saveFloor(floor);
            return floor;
        }
    }

    @Override
    public Room addRoom(String floorId, int capacity, Set<Amenity> amenities) {
        if (capacity <= 0) {
            throw new ValidationException("capacity must be positive");
        }
        Floor floor = floor(floorId);
        Room room = new Room(nextId("R"), floorId, capacity, amenities == null ? Set.of() : amenities);
        floor.addRoom(room);
        resources.saveRoom(room);
        return room;
    }

    @Override
    public Employee addEmployee(String name, Role role) {
        if (isBlank(name)) {
            throw new ValidationException("name is required");
        }
        if (role == null) {
            throw new ValidationException("role is required");
        }
        Employee employee = new Employee(nextId("E"), name, role);
        resources.saveEmployee(employee);
        return employee;
    }

    // Operational flags are stored per level and NOT copied down to children.
    // Whether a room is bookable is computed on read (room && floor && building),
    // so switching a building off and on again restores the exact previous state.
    @Override
    public void setBuildingOperational(String buildingId, boolean operational) {
        building(buildingId).setOperational(operational);
    }

    @Override
    public void setFloorOperational(String floorId, boolean operational) {
        floor(floorId).setOperational(operational);
    }

    @Override
    public void setRoomOperational(String roomId, boolean operational) {
        room(roomId).setOperational(operational);
    }

    @Override
    public List<Booking> getBookingsForRoom(String roomId, Instant from) {
        room(roomId);                          // NotFoundException for unknown rooms
        return bookings.findByRoom(roomId, requireFrom(from));
    }

    @Override
    public List<Booking> getBookingsForEmployee(String employeeId, Instant from) {
        resources.findEmployee(employeeId)
                 .orElseThrow(() -> new NotFoundException("employee", employeeId));
        return bookings.findByOrganizer(employeeId, requireFrom(from));
    }

    // ----- lookups that translate "missing" into NotFoundException -----

    private Building building(String id) {
        return resources.findBuilding(id).orElseThrow(() -> new NotFoundException("building", id));
    }

    private Floor floor(String id) {
        return resources.findFloor(id).orElseThrow(() -> new NotFoundException("floor", id));
    }

    private Room room(String id) {
        return resources.findRoom(id).orElseThrow(() -> new NotFoundException("room", id));
    }

    private static Instant requireFrom(Instant from) {
        if (from == null) {
            throw new ValidationException("from is required");
        }
        return from;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
