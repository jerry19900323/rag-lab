package com.example.raglab.application;

public class UserNotFoundException extends RuntimeException {
    public UserNotFoundException() { super("User was not found"); }
}
