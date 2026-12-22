/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.metrics;

import java.util.function.BooleanSupplier;
import org.dozerdb.test.WaitLimit;

/**
 * Bounded polling for the exporter tests: an exporter writes on its own schedule, so a test waits for the
 * external surface (a file, a row) to show the expected state, and fails with the description and a thread dump
 * once the tests' wait limit has passed. The wait itself is {@link WaitLimit#until}, shared by every module.
 */
public final class Await {

    private Await() {}

    public static void until(String description, BooleanSupplier condition) {
        WaitLimit.until(description, condition::getAsBoolean);
    }
}
