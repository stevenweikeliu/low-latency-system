package com.vampireteeth.trading;

/**
 * Factories for stackless exceptions used on expected rejection and repeated error paths.
 * These avoid the JVM filling in a stack trace for exceptions that are preallocated or
 * rethrown frequently.
 */
final class StacklessExceptions {

    private StacklessExceptions() {
    }

    static IllegalStateException illegalState(String message) {
        return illegalState(message, null);
    }

    static IllegalStateException illegalState(String message, Throwable cause) {
        return new StacklessIllegalStateException(message, cause);
    }

    static IllegalArgumentException illegalArgument(String message) {
        return new StacklessIllegalArgumentException(message);
    }

    private static final class StacklessIllegalStateException extends IllegalStateException {

        private StacklessIllegalStateException(String message, Throwable cause) {
            super(message, cause);
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    private static final class StacklessIllegalArgumentException extends IllegalArgumentException {

        private StacklessIllegalArgumentException(String message) {
            super(message);
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }
}
