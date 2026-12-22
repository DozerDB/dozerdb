/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.dozerdb.security.TrustedHttpsClient;

/** Calls the product's provider transport in an independent JVM with an explicit test CA. */
class TrustedHttpsProbe {
    public static void main(String[] args) throws Exception {
        // Not a wait limit: the product's own read deadline under test, which the check's provider stall must outlast.
        try (var client = args[1].equals("JVM") ? new TrustedHttpsClient()
                : new TrustedHttpsClient(Path.of(args[1]), Duration.ofSeconds(3), 1024)) {
            System.out.println(new String(client.get(URI.create(args[0])), java.nio.charset.StandardCharsets.UTF_8));
        }
    }
}
