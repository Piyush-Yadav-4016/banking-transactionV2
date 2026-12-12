package dev.bankdemo;

import java.util.UUID;

record Result(Outcome outcome, String canonicalStatus, String reason, UUID correlationId) {
    enum Outcome { SUCCESS, REJECTED, FAILED, REPLAY, CONFLICT, UNRESOLVED }
}
