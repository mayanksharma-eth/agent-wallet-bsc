package com.agentwallet;

public class DeveloperApiException extends RuntimeException {
    final int status;
    final String code;
    DeveloperApiException(int status, String code, String message) { super(message); this.status = status; this.code = code; }
    static DeveloperApiException notFound() { return new DeveloperApiException(404, "NOT_FOUND", "Resource not found."); }
}
