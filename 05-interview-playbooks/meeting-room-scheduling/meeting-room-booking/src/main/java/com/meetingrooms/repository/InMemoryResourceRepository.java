package com.meetingrooms.repository;

import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Room;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory maps keyed by ID. */
public class InMemoryResourceRepository implements ResourceRepository {

    private final Map<String, Building> buildings = new ConcurrentHashMap<>();
    private final Map<String, Floor> floors = new ConcurrentHashMap<>();
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<String, Employee> employees = new ConcurrentHashMap<>();

    @Override public void saveBuilding(Building b) { buildings.put(b.getBuildingId(), b); }
    @Override public void saveFloor(Floor f)       { floors.put(f.getFloorId(), f); }
    @Override public void saveRoom(Room r)         { rooms.put(r.getRoomId(), r); }
    @Override public void saveEmployee(Employee e) { employees.put(e.getEmployeeId(), e); }

    @Override public Optional<Building> findBuilding(String id) { return Optional.ofNullable(id == null ? null : buildings.get(id)); }
    @Override public Optional<Floor> findFloor(String id)       { return Optional.ofNullable(id == null ? null : floors.get(id)); }
    @Override public Optional<Room> findRoom(String id)         { return Optional.ofNullable(id == null ? null : rooms.get(id)); }
    @Override public Optional<Employee> findEmployee(String id) { return Optional.ofNullable(id == null ? null : employees.get(id)); }

    @Override public Collection<Room> allRooms() { return Collections.unmodifiableCollection(rooms.values()); }
}
