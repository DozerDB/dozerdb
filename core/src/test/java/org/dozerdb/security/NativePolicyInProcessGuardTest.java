/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.impl.coreapi.TransactionImpl;

/**
 * A change with no user name is taken for in-process code. No client can have an empty user name, so this state
 * cannot be produced through a connector; the policy refuses it all the same if it ever meets a client's leased
 * context without a name, instead of trusting it with full access.
 */
class NativePolicyInProcessGuardTest {
    @Test
    void aLeasedContextWithoutAUserNameIsRefusedAndNotTakenForInProcessCode() throws Exception {
        var policy = new NativePolicy();
        var system = mock(GraphDatabaseService.class);
        // The policy serves logins: the state after start-up, which only a started server reaches otherwise.
        var serving = NativePolicy.class.getDeclaredField("system");
        serving.setAccessible(true);
        serving.set(policy, system);
        var context = mock(SecurityContext.class, withSettings().extraInterfaces(LeasedSecurityContext.class));
        var kernel = mock(KernelTransaction.class);
        when(kernel.securityContext()).thenReturn(context);
        var transaction = mock(TransactionImpl.class);
        when(transaction.kernelTransaction()).thenReturn(kernel);
        var data = mock(TransactionData.class);
        when(data.username()).thenReturn("");

        assertThatThrownBy(() -> policy.evidenceListener().beforeCommit(data, transaction, system))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a user name");
    }
}
