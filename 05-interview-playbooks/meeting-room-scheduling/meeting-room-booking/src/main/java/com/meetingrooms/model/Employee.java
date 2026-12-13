package com.meetingrooms.model;

import java.util.Objects;

/** A person who can organize bookings. Immutable. */
public final class Employee {
    private final String employeeId;
    private final String name;
    private final Role role;

    public Employee(String employeeId, String name, Role role) {
        this.employeeId = Objects.requireNonNull(employeeId);
        this.name = Objects.requireNonNull(name);
        this.role = Objects.requireNonNull(role);
    }

    public String getEmployeeId() { return employeeId; }
    public String getName()       { return name; }
    public Role getRole()         { return role; }
}
