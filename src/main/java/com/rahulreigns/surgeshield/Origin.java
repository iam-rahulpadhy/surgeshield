package com.rahulreigns.surgeshield;

/** Only transient errors may trigger stale-if-error. */
@FunctionalInterface
interface Origin {
    enum Status { OK, CACHED, MISSING, TRANSIENT_ERROR, PERMANENT_ERROR, OVERLOADED }
    record Result(Status status, String value) {
        static Result ok(String value) { return new Result(Status.OK, value); }
        static Result error(Status status) { return new Result(status, null); }
    }
    Result load(String tenant, String key) throws Exception;
}
