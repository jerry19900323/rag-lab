package com.example.raglab.application;

public class DepartmentNotFoundException extends RuntimeException {
    public DepartmentNotFoundException() { super("Department was not found"); }
}
