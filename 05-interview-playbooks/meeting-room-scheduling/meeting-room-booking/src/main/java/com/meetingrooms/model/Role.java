package com.meetingrooms.model;

/**
 * Role of an employee. Stored so admin authorization can be added later;
 * authorization itself is out of scope (see doc, Scope).
 */
public enum Role {
    EMPLOYEE,
    ADMIN
}
