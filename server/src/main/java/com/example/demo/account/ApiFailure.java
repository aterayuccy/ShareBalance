package com.example.demo.account;

/** A stable error code understood by the account and portfolio clients. */
public class ApiFailure extends RuntimeException {
    private final int status;

    public ApiFailure(int status, String code) {
        super(code);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
