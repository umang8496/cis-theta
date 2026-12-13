package com.meetingrooms.repository;

import com.meetingrooms.model.Building;
import com.meetingrooms.model.Employee;
import com.meetingrooms.model.Floor;
import com.meetingrooms.model.Room;

import java.util.Collection;
import java.util.Optional;

/** Storage for the resource hierarchy and employees. Pure storage, no business rules. */
public interface ResourceRepository {

    void saveBuilding(Building building);
    void saveFloor(Floor floor);
    void saveRoom(Room room);
    void saveEmployee(Employee employee);

    Optional<Building> findBuilding(String buildingId);
    Optional<Floor> findFloor(String floorId);
    Optional<Room> findRoom(String roomId);
    Optional<Employee> findEmployee(String employeeId);

    /** All rooms, in no particular order. Used by search. */
    Collection<Room> allRooms();
}
