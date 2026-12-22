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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import org.neo4j.graphdb.Direction;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.internal.kernel.api.security.AdminActionOnResource;
import org.neo4j.internal.kernel.api.security.PermissionState;
import org.neo4j.internal.kernel.api.security.PrivilegeAction;
import org.neo4j.internal.kernel.api.security.Segment;
import org.neo4j.server.security.systemgraph.versions.KnownCommunitySecurityComponentVersion;

/**
 * Finds out whether a policy still has an active native administrator: a user that is not suspended, has a
 * native password and may both grant and revoke privileges. Such a user can restore every other right, its own
 * included, so while one remains nobody is locked out of security administration; without one only a start with
 * authentication disabled leads back, which the hardened profile refuses.
 */
final class AdministratorGuard {
    /**
     * The recorded actions through which a commit can take an administrator away: a role or membership removed, a
     * right revoked or denied, a user dropped, suspended or left without a native password.
     */
    private static final Set<String> REMOVING = Set.of(
            NativeRolePolicy.ACTION_DROP_ROLE,
            NativeRolePolicy.ACTION_REVOKE_ROLE,
            NativeRolePolicy.ACTION_ASSIGN_PRIVILEGE,
            NativeRolePolicy.ACTION_REMOVE_PRIVILEGE,
            NativePolicy.ACTION_DROP_USER,
            NativePolicy.ACTION_NATIVE_USER_CHANGE);

    private static final List<AdminActionOnResource> REQUIRED = List.of(
            new AdminActionOnResource(
                    PrivilegeAction.ASSIGN_PRIVILEGE, AdminActionOnResource.DatabaseScope.ALL, Segment.ALL),
            new AdminActionOnResource(
                    PrivilegeAction.REMOVE_PRIVILEGE, AdminActionOnResource.DatabaseScope.ALL, Segment.ALL));

    private AdministratorGuard() {}

    static boolean mayRemoveAdministrator(Set<String> actions) {
        for (var action : actions) if (REMOVING.contains(action)) return true;
        return false;
    }

    /** Whether the policy, as {@code tx} sees it, has an active native administrator. */
    static boolean administratorRemains(Transaction tx) {
        var publicRole = tx.findNode(NativePolicy.ROLE, "name", "PUBLIC");
        List<PolicyPrivilege> everyone = publicRole == null ? List.of() : NativeRolePolicy.privileges(publicRole);
        var byRole = new HashMap<Node, List<PolicyPrivilege>>();
        try (var users = tx.findNodes(NativePolicy.USER)) {
            while (users.hasNext()) {
                var user = users.next();
                if ((boolean) user.getProperty("suspended", false)
                        || !user.hasProperty(KnownCommunitySecurityComponentVersion.USER_CREDENTIALS)) continue;
                var privileges = new ArrayList<>(everyone);
                try (var memberships = user.getRelationships(Direction.OUTGOING, NativePolicy.MEMBER)) {
                    for (var membership : memberships)
                        privileges.addAll(
                                byRole.computeIfAbsent(membership.getEndNode(), NativeRolePolicy::privileges));
                }
                if (administers(privileges)) return true;
            }
        }
        return false;
    }

    private static boolean administers(List<PolicyPrivilege> privileges) {
        var snapshot = new NativePolicy.Snapshot("", 0, Set.of(), privileges, Set.of());
        for (var required : REQUIRED)
            // DBMS privileges have no home-scoped form, so the home database plays no part here.
            if (snapshot.adminPermission(required, "") != PermissionState.EXPLICIT_GRANT) return false;
        return true;
    }
}
