package com.example.raglab.application;

public class AccessDeniedException extends RuntimeException {
    public AccessDeniedException() { super("Access to this resource is not allowed"); }
}
