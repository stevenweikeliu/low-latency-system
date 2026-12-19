package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StacklessExceptionsTest {

    @Test
    void createsStacklessIllegalStateWithMessage() {
        IllegalStateException exception = StacklessExceptions.illegalState("book full");

        assertThat(exception)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("book full");
        assertThat(exception.getCause()).isNull();
        assertThat(exception.getStackTrace()).isEmpty();
    }

    @Test
    void createsStacklessIllegalStateWithCause() {
        Throwable cause = new RuntimeException("boom");

        IllegalStateException exception = StacklessExceptions.illegalState("rotation failed", cause);

        assertThat(exception)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("rotation failed")
                .hasCause(cause);
        assertThat(exception.getStackTrace()).isEmpty();
    }

    @Test
    void createsStacklessIllegalArgumentWithMessage() {
        IllegalArgumentException exception = StacklessExceptions.illegalArgument("record does not fit");

        assertThat(exception)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("record does not fit");
        assertThat(exception.getCause()).isNull();
        assertThat(exception.getStackTrace()).isEmpty();
    }
}
