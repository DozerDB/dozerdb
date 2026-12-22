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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import org.dozerdb.security.PolicyPrivilege.SegmentKind;
import org.neo4j.dbms.database.SystemGraphComponent;
import org.neo4j.graphdb.Direction;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.graphdb.event.TransactionEventListener;
import org.neo4j.graphdb.event.TransactionEventListenerAdapter;
import org.neo4j.internal.kernel.api.security.*;

/** Protected native authority. Credentials remain exclusively owned by Community security. */
public final class NativePolicy implements SystemGraphComponent {
    static final Label POLICY = Label.label("DozerSecurityPolicy");
    static final Label ROLE = Label.label("DozerSecurityRole");
    static final Label USER = Label.label("User");
    static final Label EVIDENCE = Label.label("DozerSecurityEvidence");
    static final RelationshipType MEMBER = RelationshipType.withName("DOZER_MEMBER");
    static final Label AUTH = Label.label("Auth");
    static final RelationshipType HAS_AUTH = RelationshipType.withName("HAS_AUTH");
    private volatile GraphDatabaseService system;
    private final AuthorizationLifecycle lifecycle;

    public NativePolicy() {
        this(AuthorizationLifecycle.NONE);
    }

    public NativePolicy(AuthorizationLifecycle lifecycle) {
        this.lifecycle = lifecycle;
    }

    private final java.util.concurrent.atomic.AtomicLong publishedRevision =
            new java.util.concurrent.atomic.AtomicLong(-1);
    private final Object ordering = new Object();
    private final Set<AuthorizationLease> leases = new HashSet<>();
    /** What each published revision reached, for the revisions after {@link #reachFloor}. */
    private final java.util.concurrent.ConcurrentHashMap<Long, Reach> reaches =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Revisions up to this one have no recorded reach: authority read before it counts as changed. */
    private volatile long reachFloor = -1;

    private static final int REACH_HISTORY = 4096;

    /**
     * What a committed policy change can take authority from: the users, roles and role names it touched, or
     * everyone. Authority depends on the keys it was read from; a change reaches it when they share one.
     */
    record Reach(boolean everyone, Set<String> keys) {
        static final Reach EVERYONE = new Reach(true, Set.of());
        /** Every authority admitted by an external provider depends on this key. */
        static final String EXTERNAL = "external";

        Reach {
            keys = Set.copyOf(keys);
        }

        static String user(String id) {
            return "user:" + id;
        }

        static String role(String id) {
            return "role:" + id;
        }

        /** A role name an external provider selected, whether or not a role of that name exists yet. */
        static String roleName(String name) {
            return "role-name:" + name;
        }

        /** Whether this reach concerns authority read from {@code dependencies}. */
        boolean concerns(Set<String> dependencies) {
            if (everyone) return true;
            for (var key : keys) if (dependencies.contains(key)) return true;
            return false;
        }
    }

    /**
     * Whether a change published after {@code since} reached authority read from {@code dependencies} at that
     * revision. Lock-free; anything this cannot rule out, such as a revision with no recorded reach, is a change.
     */
    boolean changedSince(long since, Set<String> dependencies) {
        long current = publishedRevision.get();
        if (current == since) return false;
        if (current < since || since < reachFloor) return true;
        for (long revision = since + 1; revision <= current; revision++) {
            var reach = reaches.get(revision);
            if (reach == null || reach.concerns(dependencies)) return true;
        }
        return false;
    }

    /**
     * The changes one policy transaction made. Each is recorded with its action, the identifiers its security
     * event names and the {@link Reach} keys of the authority it can reduce, in one call, so no action is recorded
     * without its reach. A change recorded with no reach key reaches everyone.
     */
    static final class RecordedChanges {
        private final Set<String> targets = new TreeSet<>();
        private final Set<String> actions = new TreeSet<>();
        private final Set<String> reachKeys = new HashSet<>();
        private boolean reachesEveryone;

        void record(String action, String target, String... reach) {
            record(action, List.of(target), List.of(reach));
        }

        void record(String action, List<String> targets, List<String> reach) {
            actions.add(action);
            this.targets.addAll(targets);
            if (reach.isEmpty()) reachesEveryone = true;
            else reachKeys.addAll(reach);
        }

        Set<String> actions() {
            return actions;
        }

        Set<String> targets() {
            return targets;
        }

        /** Whose open work the recorded changes end: everyone's when any change's reach is not known. */
        Reach reach() {
            return reachesEveryone || reachKeys.isEmpty() ? Reach.EVERYONE : new Reach(false, reachKeys);
        }
    }

    private Publication pendingPublication;
    private boolean pendingIrreversible;

    // Both indexes are guarded by ordering. Only the stable principal key can answer an admission.
    // The name index serves pending credential checks and home database routing, never authorization.
    private static final int REMEMBERED_LIMIT = 8192;
    private final java.util.LinkedHashMap<String, Authority> authorities = new java.util.LinkedHashMap<>();
    private final HashMap<String, String> principals = new HashMap<>();

    /** A login remembers only its identity until a locked read collects both identity and policy. */
    record Authority(Identity identity, Snapshot snapshot) {
        Authority atRevision(long revision) {
            if (snapshot.revision() == revision) return this;
            return new Authority(
                    identity.atRevision(revision),
                    new Snapshot(
                            snapshot.principalId(),
                            revision,
                            snapshot.roles(),
                            snapshot.privileges(),
                            snapshot.dependencies()));
        }
    }

    Object ordering() {
        return ordering;
    }

    long publishedRevision() {
        return publishedRevision.get();
    }

    void register(AuthorizationLease lease) {
        synchronized (ordering) {
            assertAvailable(lease);
            lease.assertValid();
            leases.add(lease);
        }
    }

    /** A policy writer waits for no other: while any publication is pending it is refused, to be retried. */
    private void assertNonePending() {
        synchronized (ordering) {
            if (pendingPublication != null) throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
        }
    }

    /**
     * While a publication is pending, authority it reaches obtains no new permission and is refused, to be
     * retried, rather than use the policy the change replaces. Authority it does not reach is the same before and
     * after the change, and goes on.
     */
    void assertAvailable(AuthorizationLease lease) {
        synchronized (ordering) {
            if (pendingReaches(lease.origin().dependencies()))
                throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
        }
    }

    /** Whether a publication is pending whose reach concerns authority read from {@code dependencies}. */
    private boolean pendingReaches(Set<String> dependencies) {
        return pendingPublication != null && pendingPublication.reach().concerns(dependencies);
    }

    void commitPermitted(AuthorizationLease lease) {
        synchronized (ordering) {
            if (pendingPublication != null && pendingPublication.owner() != lease) assertAvailable(lease);
        }
    }

    /** The name index can supply identity facts even when a change concerns the user's roles. */
    private Identity rememberedIdentity(String name, boolean onlyWhilePending) {
        synchronized (ordering) {
            if (onlyWhilePending && pendingPublication == null) return null;
            var entry = authorities.get(principals.get(name));
            if (entry != null && name.equals(entry.identity().name())) {
                var identity = entry.identity();
                var dependencies = Set.of(Reach.user(identity.principalId()));
                if (!pendingReaches(dependencies) && !changedSince(identity.revision(), dependencies))
                    return identity.atRevision(publishedRevision.get());
            }
            assertNonePending();
            return null;
        }
    }

    private void remember(Authority entry) {
        synchronized (ordering) {
            var identity = entry.identity();
            if (identity.revision() != publishedRevision.get()) return;
            var id = identity.principalId();
            var previous = authorities.get(id);
            if (previous != null) {
                // A fresh credential check alone must neither discard nor advance an earlier policy read.
                if (entry.snapshot() == null
                        && previous.snapshot() != null
                        && !changedSince(
                                previous.identity().revision(),
                                previous.snapshot().dependencies())) return;
                principals.remove(previous.identity().name(), id);
            } else if (authorities.size() >= REMEMBERED_LIMIT) {
                var oldest = authorities.entrySet().iterator().next();
                principals.remove(oldest.getValue().identity().name(), oldest.getKey());
                authorities.remove(oldest.getKey());
            }
            authorities.put(id, entry);
            principals.put(identity.name(), id);
        }
    }

    /** Output follows the same ordering point as final commit permission: the pending reservation. */
    void outputPermitted(AuthorizationLease lease) {
        commitPermitted(lease);
    }

    /** The owner's commit begins its append to the transaction log: its pending change can no longer be given up. */
    void storageCommitStarted(AuthorizationLease lease) {
        synchronized (ordering) {
            if (pendingPublication != null && pendingPublication.owner() == lease) pendingIrreversible = true;
        }
    }

    /**
     * The publication of a change made by in-process code, which has no lease: like a client's, it closes new
     * permissions until it commits. It then ends every lease admitted under the earlier revision, whatever it
     * changed.
     */
    private Publication reserveInProcessPublication() {
        synchronized (ordering) {
            assertNonePending();
            var publication = new Publication(publishedRevision.get() + 1, null, null, Reach.EVERYONE);
            pendingPublication = publication;
            pendingIrreversible = false;
            return publication;
        }
    }

    private Publication reservePublication(AuthorizationLease owner, Reach reach) {
        synchronized (ordering) {
            assertNonePending();
            owner.assertValid();
            if (!leases.contains(owner)) throw new IllegalStateException("Policy mutation has no admitted owner");
            // Policy writers stay ordered by generation: one admitted before another writer's publication is
            // refused whether or not that publication reached it, and its client retries on the current policy.
            if (owner.origin().policyRevision() != publishedRevision.get())
                throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
            var publication =
                    new Publication(publishedRevision.get() + 1, owner.origin().id(), owner, reach);
            pendingPublication = publication;
            pendingIrreversible = false;
            return publication;
        }
    }

    private void publicationRolledBack(Publication publication) {
        synchronized (ordering) {
            if (pendingPublication != publication) return;
            if (!pendingIrreversible) pendingPublication = null;
            // A commit that failed before its log append began stored nothing: the change is given up, and its
            // author can make it again. Once the append began, a failure can have an uncertain log outcome: what
            // the stores hold is not known, so the reach recorded for the change no longer bounds it. Keep new
            // permissions closed
            // for everyone until durable policy is reconciled at restart.
            else
                pendingPublication = new Publication(
                        publication.revision(), publication.originId(), publication.owner(), Reach.EVERYONE);
        }
    }

    void retire(AuthorizationLease lease) {
        synchronized (ordering) {
            leases.remove(lease);
        }
    }

    private void publish(Publication publication) {
        var cancellations = new ArrayList<Runnable>();
        synchronized (ordering) {
            if (pendingPublication != publication)
                throw new IllegalStateException("Committed policy publication does not match its reservation");
            long previous = publishedRevision.get();
            // The reach is readable before the revision that makes lock-free readers look for it.
            reaches.put(publication.revision(), publication.reach());
            long current = publishedRevision.accumulateAndGet(publication.revision(), Math::max);
            // Revisions advance by one, so each publication past the bound forgets exactly one reach.
            if (current - REACH_HISTORY > reachFloor) {
                reachFloor = current - REACH_HISTORY;
                reaches.remove(reachFloor);
            }
            pendingPublication = null;
            pendingIrreversible = false;
            for (var lease : leases) {
                // A lease already ended without a signal, as its own author's change leaves it, is signalled by
                // the next publication, whatever that one reaches. Only a publication that reaches a lease is the
                // cause of its end, and only if nothing ended it before: the signal changes no recorded cause.
                if (publication.reach().concerns(lease.origin().dependencies())) lease.endByPolicyChange();
                if (lease.ended()) {
                    var cancellation = lease.cancellationAfterEnd();
                    if (cancellation != null && !lease.origin().id().equals(publication.originId()))
                        cancellations.add(cancellation);
                } else lease.advanceCleared(previous, current);
            }
        }
        // No registry monitor or policy-store I/O spans kernel cancellation.
        for (var cancellation : cancellations) cancellation.run();
    }

    private String serverId = "unknown";
    private SecurityMigration migration;
    private boolean hardened;
    /** Whether the start-up transaction in progress changes an initialized policy and stages its own events. */
    private boolean startupChange;

    private boolean authenticationEnabled = true;
    private boolean nativeAuthentication = true;
    private SecurityEvidenceLog evidenceLog = SecurityEvidenceLog.NONE;
    /** Events of the start-up transaction in progress, written to the security log once it has committed. */
    private final List<java.util.Map<String, Object>> staged = new ArrayList<>();
    /** Findings of a start-up transaction and the warning each carries, written when it has committed. */
    private final List<java.util.Map.Entry<java.util.Map<String, Object>, String>> stagedFindings = new ArrayList<>();

    private org.neo4j.logging.InternalLog log = org.neo4j.logging.NullLog.getInstance();
    private org.neo4j.logging.InternalLog operatorLog = org.neo4j.logging.NullLog.getInstance();

    /** Who a policy change made without an authenticated user is attributed to. */
    public static final String AUTHENTICATION_DISABLED_ACTOR = "authentication-disabled";

    static final String BOOTSTRAP_ACTOR = "local-bootstrap";
    /** Who a policy change made by code inside the server, with no user, is attributed to. */
    static final String IN_PROCESS_ACTOR = "in-process";

    /** Recorded user actions that can take an administrator away. */
    static final String ACTION_DROP_USER = "DROP_USER";

    static final String ACTION_NATIVE_USER_CHANGE = "NATIVE_USER_CHANGE";

    /** The security log's reason for a refused attempt to remove the last administrator. */
    static final String LAST_ADMINISTRATOR_REASON = "LAST_ADMINISTRATOR";

    static final String LAST_ADMINISTRATOR_MESSAGE =
            "This change is refused because it would leave no active native administrator: afterwards no active"
                    + " user with a native password could grant and revoke privileges, and nobody could restore"
                    + " access. Give another active native user these rights first.";

    /** A policy change that would lock every account out of security administration. */
    static final class LastAdministratorRefused extends IllegalStateException {
        LastAdministratorRefused() {
            super(LAST_ADMINISTRATOR_MESSAGE);
        }
    }

    /** The debug log and the operator's log; a startup finding the operator must see goes to both. */
    public void logs(org.neo4j.logging.InternalLog log, org.neo4j.logging.InternalLog operatorLog) {
        this.log = log;
        this.operatorLog = operatorLog;
    }

    private void warn(String message) {
        log.warn(message);
        operatorLog.warn(message);
    }

    /**
     * With authentication disabled no login is admitted and no lease exists: policy changes are still recorded,
     * attributed to {@link #AUTHENTICATION_DISABLED_ACTOR}.
     */
    public void authenticationEnabled(boolean enabled) {
        this.authenticationEnabled = enabled;
    }

    /**
     * Whether native users can log in at all. When the native provider is not an authentication provider no
     * native account can administer anything, so the last-administrator guard has nothing to protect.
     */
    public void nativeAuthentication(boolean configured) {
        this.nativeAuthentication = configured;
    }

    /** Where committed policy changes and refused attempts are written. */
    public void evidenceLog(SecurityEvidenceLog evidenceLog) {
        this.evidenceLog = evidenceLog;
    }

    public void serverId(String serverId) {
        this.serverId = serverId;
    }

    /** In the hardened profile an installation without a role policy is converted only by a reviewed plan. */
    public void hardened(boolean hardened) {
        this.hardened = hardened;
    }

    /** Installs the upgrade path; without it an installation without a role policy always refuses startup. */
    public void migration(SecurityMigration migration) {
        this.migration = migration;
    }

    /**
     * @param dependencies the {@link Reach} keys this authority was read from: a later change that touches none of
     *     them cannot have reduced it
     */
    public record Snapshot(
            String principalId,
            long revision,
            Set<String> roles,
            List<PolicyPrivilege> privileges,
            Set<String> dependencies) {
        public Snapshot {
            roles = Set.copyOf(roles);
            privileges = List.copyOf(privileges);
            dependencies = Set.copyOf(dependencies);
        }

        public PermissionState permission(PrivilegeAction action, String database, String home) {
            return permission(action, database, home, privilege -> true);
        }

        PermissionState permission(
                PrivilegeAction action, String database, String home, Predicate<PolicyPrivilege> matches) {
            return permission(privilege ->
                    privilege.covers(action) && privilege.inDatabase(database, home) && matches.test(privilege));
        }

        private PermissionState permission(Predicate<PolicyPrivilege> matches) {
            boolean granted = false;
            for (var privilege : privileges)
                if (matches.test(privilege)) {
                    if (privilege.denied()) return PermissionState.EXPLICIT_DENY;
                    granted = true;
                }
            return granted ? PermissionState.EXPLICIT_GRANT : PermissionState.NOT_GRANTED;
        }

        public PermissionState adminPermission(AdminActionOnResource requested, String home) {
            return permission(privilege -> {
                if (!privilege.segment().equals(SegmentKind.DATABASE)
                        && !privilege.segment().equals(SegmentKind.USER)) return false;
                Segment segment = privilege.segment().equals(SegmentKind.USER)
                        ? (privilege.qualifier().wildcard()
                                ? UserSegment.ALL
                                : new UserSegment(privilege.qualifier().value()))
                        : Segment.ALL;
                var scope = privilege.scope().equals("HOME")
                        ? new AdminActionOnResource.DatabaseScope(home)
                        : privilege.scope().equals("*") || privilege.scope().equals("DBMS")
                                ? AdminActionOnResource.DatabaseScope.ALL
                                : new AdminActionOnResource.DatabaseScope(privilege.scope());
                return new AdminActionOnResource(privilege.action(), scope, segment).matches(requested);
            });
        }
    }

    @Override
    public Name componentName() {
        return new Name("dozer-security");
    }

    @Override
    public Status detect(Transaction tx) {
        var state = tx.findNode(POLICY, "id", "native");
        if (state == null) return Status.UNINITIALIZED;
        return ((Number) state.getProperty("schema")).intValue() == 2 ? Status.CURRENT : Status.UNSUPPORTED_FUTURE;
    }

    @Override
    public void initializeSystemGraph(GraphDatabaseService system, boolean firstInitialization) {
        try (var tx = system.beginTx()) {
            var status = detect(tx);
            if (status == Status.CURRENT) {
                var state = tx.findNode(POLICY, "id", "native");
                // Without the upgrade path nothing is pending and no plan is read.
                if (migration != null) {
                    if (SecurityMigration.unreviewed(state).isEmpty()) migration.initializedPolicy(state);
                    else {
                        startupChange = true;
                        if (migration.narrow(tx, this, state, serverId)) {
                            migration.reached(SecurityMigration.Phase.STAGED);
                            tx.commit();
                            writeStaged();
                            migration.reached(SecurityMigration.Phase.COMMITTED);
                        } else if (hardened)
                            // The hardened profile serves no account an upgrade made an administrator unreviewed.
                            throw migration.unreviewedInHardenedProfile(tx, state);
                    }
                }
            } else if (status != Status.UNINITIALIZED) {
                throw new IllegalStateException(
                        "Unsupported DozerDB security policy schema; restore a compatible binary and policy.");
            } else if (!firstInitialization) {
                if (migration == null) throw new IllegalStateException(SecurityMigration.REQUIRED);
                // A plan is always an explicit conversion; without one only the hardened profile requires it.
                if (hardened || migration.planPresent()) migration.convert(tx, this, serverId);
                else migration.keepAccess(tx, this, serverId);
                migration.reached(SecurityMigration.Phase.STAGED);
                tx.commit();
                writeStaged();
                migration.reached(SecurityMigration.Phase.COMMITTED);
            } else {
                createState(tx, 1L);
                var admin = NativeRolePolicy.initializeBuiltins(tx);
                try (var users = tx.findNodes(USER)) {
                    if (!users.hasNext()) throw new IllegalStateException("Native bootstrap user is missing");
                    var user = users.next();
                    if (users.hasNext())
                        throw new IllegalStateException("Explicit native user-to-role migration is required");
                    user.createRelationshipTo(admin, MEMBER);
                    stage(tx, 1, "BOOTSTRAP", BOOTSTRAP_ACTOR, new String[] {(String) user.getProperty("id")});
                }
                tx.commit();
                writeStaged();
            }
        } finally {
            staged.clear();
            stagedFindings.clear();
            startupChange = false;
        }
        try (var tx = system.beginTx()) {
            var state = tx.findNode(POLICY, "id", "native");
            long revision = ((Number) state.getProperty("revision")).longValue();
            synchronized (ordering) {
                authorities.clear();
                principals.clear();
                reaches.clear();
                reachFloor = revision;
                publishedRevision.set(revision);
            }
            remindUnreviewed(tx, state);
            if (migration != null) remindIgnored(tx, state);
        }
        // From here on this start serves logins; changes committed before it were made by startup itself.
        this.system = system;
    }

    /**
     * Every start names, by kind and count, the security records another edition left in the system database, which
     * this installation ignores and never converts or deletes: in the operator's log and the debug log, and as one
     * security log entry.
     */
    private void remindIgnored(Transaction tx, Node state) {
        var counts = SecurityMigration.storedPolicyFromAnotherEdition(tx, state);
        if (counts.isEmpty()) return;
        long revision = ((Number) state.getProperty("revision")).longValue();
        var event = evidence(
                tx, revision, SecurityMigration.ACTION_IGNORED, SecurityMigration.UPGRADE_ACTOR, true, new String[0]);
        event.put("outcome", SecurityMigration.IGNORED);
        event.put("reason", SecurityMigration.IGNORED_REASON);
        event.put(
                "changes",
                counts.entrySet().stream()
                        .map(entry -> entry.getKey() + "=" + entry.getValue())
                        .toArray(String[]::new));
        evidenceLog.pending(event);
        warn("The system database holds security records from another edition that DozerDB ignores and leaves"
                + " unchanged: " + SecurityMigration.describe(counts) + ". They grant, deny, restrict and link"
                + " nothing here; access comes from this installation's roles only. Narrow access with GRANT ROLE and"
                + " REVOKE ROLE or, while accounts the upgrade kept are unreviewed, with a security migration plan"
                + " written to " + migration.planFile() + " from the preflight report " + migration.reportFile()
                + ". Replay the other edition's access rules as commands if they should apply. This warning"
                + " repeats at every start while the records remain.");
    }

    /**
     * Every start names each account an upgrade made an administrator until an operator has reviewed it: in the
     * operator's log and the debug log, and as one security log entry per account.
     */
    private void remindUnreviewed(Transaction tx, Node state) {
        var pending = SecurityMigration.unreviewed(state);
        if (pending.isEmpty()) return;
        var admin = NativeRolePolicy.find(tx, "admin");
        long revision = ((Number) state.getProperty("revision")).longValue();
        var names = new TreeSet<String>();
        for (var id : pending) {
            var user = tx.findNode(USER, "id", id);
            if (user == null) continue;
            String name = PolicyAuditEvent.safe((String) user.getProperty("name"));
            names.add(name);
            var targets = admin == null ? new String[] {id} : new String[] {id, (String) admin.getProperty("id")};
            var event = evidence(
                    tx, revision, SecurityMigration.ACTION_UNREVIEWED, SecurityMigration.UPGRADE_ACTOR, true, targets);
            event.put("outcome", SecurityMigration.REVIEW_PENDING);
            event.put("reason", SecurityMigration.KEPT_ACCESS_REASON);
            event.put("account", name);
            event.put("changes", new String[] {"userId=" + id + " name=" + name});
            evidenceLog.pending(event);
        }
        for (var name : names)
            warn("The upgrade to enforced roles kept the access of account '" + name + "' by making it a member of"
                    + " the admin role, and no operator has reviewed it yet. Review it with GRANT ROLE or REVOKE"
                    + " ROLE on that account, drop the account, or apply a security migration plan. This warning"
                    + " repeats at every start until then.");
    }

    /** The protected policy state record for an initialization that ends at {@code revision}. */
    static Node createState(Transaction tx, long revision) {
        var state = tx.createNode(POLICY);
        state.setProperty("id", "native");
        state.setProperty("schema", 2);
        state.setProperty("revision", revision);
        return state;
    }

    @Override
    public void upgradeToCurrent(GraphDatabaseService system) {
        initializeSystemGraph(system, false);
    }

    /** Validate under the same monitor as publication. Lease registration checks again after lookup. */
    Authority authorization(Identity bound, String executingUser) {
        if (bound == null || !bound.name().equals(executingUser))
            throw org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedUnauthorized();
        synchronized (ordering) {
            var known = authorities.get(bound.principalId());
            if (known != null && known.snapshot() != null) {
                var snapshot = known.snapshot();
                if (!pendingReaches(snapshot.dependencies())
                        && !changedSince(snapshot.revision(), snapshot.dependencies())) {
                    var current = known.atRevision(publishedRevision.get());
                    if (current != known) authorities.put(bound.principalId(), current);
                    return current;
                }
            }
            assertNonePending();
        }

        var read = readAuthority(bound.name());
        lifecycle.nativeAuthorityLoaded(bound.name());
        synchronized (ordering) {
            var snapshot = read.snapshot();
            if (pendingReaches(snapshot.dependencies()) || changedSince(snapshot.revision(), snapshot.dependencies()))
                throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
            if (bound.principalId().equals(snapshot.principalId())) remember(read);
            return read.atRevision(publishedRevision.get());
        }
    }

    private Authority readAuthority(String name) {
        if (system == null) throw new IllegalStateException("Native policy is not initialized");
        lifecycle.nativePolicyRead(name);
        try (var tx = system.beginTx()) {
            var state = readPolicy(tx);
            var user = tx.findNode(USER, "name", name);
            if (user == null)
                throw org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedUnauthorized();
            var roles = new HashSet<String>();
            roles.add("PUBLIC");
            var privileges = new ArrayList<PolicyPrivilege>();
            var dependencies = new HashSet<String>();
            dependencies.add(Reach.user((String) user.getProperty("id")));
            var publicRole = tx.findNode(ROLE, "name", "PUBLIC");
            if (publicRole == null) throw new IllegalStateException("Required PUBLIC policy is missing");
            privileges.addAll(NativeRolePolicy.privileges(publicRole));
            dependencies.add(Reach.role((String) publicRole.getProperty("id")));
            try (var memberships = user.getRelationships(Direction.OUTGOING, MEMBER)) {
                for (var membership : memberships) {
                    var role = membership.getEndNode();
                    roles.add((String) role.getProperty("name"));
                    privileges.addAll(NativeRolePolicy.privileges(role));
                    dependencies.add(Reach.role((String) role.getProperty("id")));
                }
            }
            var snapshot = new Snapshot(
                    (String) user.getProperty("id"),
                    ((Number) state.getProperty("revision")).longValue(),
                    roles,
                    privileges,
                    dependencies);
            return new Authority(identity(user, name, state), snapshot);
        }
    }

    /** External identities resolve only selected real roles, never same-name native memberships. */
    public Snapshot externalSnapshot(String principalId, Set<String> selectedRoles) {
        if (system == null) throw new IllegalStateException("Security policy is not initialized");
        try (var tx = system.beginTx()) {
            var state = readPolicy(tx);
            var roles = new HashSet<String>();
            var privileges = new ArrayList<PolicyPrivilege>();
            var dependencies = new HashSet<String>();
            selectedRoles(tx, selectedRoles, roles, privileges, dependencies);
            return new Snapshot(
                    principalId, ((Number) state.getProperty("revision")).longValue(), roles, privileges, dependencies);
        }
    }

    /** The local user an external identity is linked to, with the authority that link carries. */
    public record Linked(String name, String home, boolean suspended, Snapshot snapshot) {}

    /**
     * Resolves an explicit user auth provider link ({@code SET AUTH 'provider' {SET ID 'id'}}) and composes the
     * linked user's authority in one consistent read: the selected provider roles that exist, PUBLIC, and the
     * user's native memberships when native authorization is configured. Returns null unless exactly one local
     * user carries this provider and identifier; a name alone never links.
     */
    public Linked linked(String provider, String id, Set<String> selectedRoles, boolean nativeRoles) {
        // Which local user a link names, and so what a pending change would have to reach, is known only from
        // the read itself: a link is resolved while no publication is pending and is refused, to be retried,
        // while one is.
        assertNonePending();
        if (system == null) throw new IllegalStateException("Security policy is not initialized");
        try (var tx = system.beginTx()) {
            var state = readPolicy(tx);
            // A link another edition stored is ignored until an administrator sets it here.
            if (SecurityMigration.ignoredLink(state, provider, id)) return null;
            Node user = null;
            try (var auths = tx.findNodes(AUTH, "provider", provider, "id", id)) {
                while (auths.hasNext()) {
                    var auth = auths.next();
                    try (var owners = auth.getRelationships(Direction.INCOMING, HAS_AUTH)) {
                        for (var owner : owners) {
                            // The link's uniqueness and the admitted-policy commit rule prevent a shared link; if
                            // a store holds one anyway, no user is chosen and the identity is not linked.
                            if (user != null) return null;
                            user = owner.getStartNode();
                        }
                    }
                }
            }
            if (user == null || !user.hasLabel(USER)) return null;
            var roles = new HashSet<String>();
            var privileges = new ArrayList<PolicyPrivilege>();
            var dependencies = new HashSet<String>();
            dependencies.add(Reach.user((String) user.getProperty("id")));
            selectedRoles(tx, selectedRoles, roles, privileges, dependencies);
            if (nativeRoles)
                try (var memberships = user.getRelationships(Direction.OUTGOING, MEMBER)) {
                    for (var membership : memberships) {
                        var role = membership.getEndNode();
                        dependencies.add(Reach.role((String) role.getProperty("id")));
                        if (roles.add((String) role.getProperty("name")))
                            privileges.addAll(NativeRolePolicy.privileges(role));
                    }
                }
            return new Linked(
                    (String) user.getProperty("name"),
                    (String) user.getProperty("homeDatabase", null),
                    (boolean) user.getProperty("suspended", false),
                    new Snapshot(
                            (String) user.getProperty("id"),
                            ((Number) state.getProperty("revision")).longValue(),
                            roles,
                            privileges,
                            dependencies));
        }
    }

    /** The policy node, read-locked so the read cannot straddle a publication, after the schema check. */
    private Node readPolicy(Transaction tx) {
        var state = tx.findNode(POLICY, "id", "native");
        if (state == null) throw new IllegalStateException("Required security policy is missing");
        tx.acquireReadLock(state);
        if (detect(tx) != Status.CURRENT) throw new IllegalStateException("Unsupported security policy schema");
        return state;
    }

    /**
     * Adds PUBLIC and the selected roles that exist, with their privileges. The documented absence-of-map mode
     * associates only existing role names. The authority depends on every selected name, also one no role has
     * yet: a role created or renamed to it later changes what the provider's selection means.
     */
    private static void selectedRoles(
            Transaction tx,
            Set<String> selected,
            Set<String> roles,
            List<PolicyPrivilege> privileges,
            Set<String> dependencies) {
        var names = new HashSet<>(selected);
        names.add("PUBLIC");
        dependencies.add(Reach.EXTERNAL);
        for (var name : names) {
            dependencies.add(Reach.roleName(name));
            var role = tx.findNode(ROLE, "name", name);
            if (role != null) dependencies.add(Reach.role((String) role.getProperty("id")));
            if (role != null && roles.add(name)) privileges.addAll(NativeRolePolicy.privileges(role));
        }
        if (!roles.contains("PUBLIC")) throw new IllegalStateException("Required PUBLIC policy is missing");
    }

    /**
     * Credential generation is an opaque revocation marker, never credential material. {@code nativeCredential}
     * tells only whether the user has a native password stored.
     */
    public record Identity(
            String principalId,
            String name,
            String home,
            boolean suspended,
            String credentialVersion,
            long revision,
            boolean nativeCredential) {
        Identity atRevision(long current) {
            return current == revision
                    ? this
                    : new Identity(principalId, name, home, suspended, credentialVersion, current, nativeCredential);
        }
    }

    /**
     * What the server knows of the user a login names, before the credential is checked.
     *
     * @param identity the user; {@code null} for a name that is no user, and for every name the server cannot
     *     answer for while {@code pending}
     * @param pending whether a policy change was committing, so that the policy store was not read. A login that
     *     does not succeed then must not tell its client more than that: which names exist is not to be learnt
     *     from which of them the server remembers.
     * @param nativePassword whether the name is a user with a native password stored, also while {@code pending}:
     *     only then does checking the credential hash the password the client sent
     */
    public record BeforeAuthentication(Identity identity, boolean pending, boolean nativePassword) {}

    /**
     * The read a login makes before it checks the credential. It never throws for a pending policy change and
     * keeps nothing: only reads made for an authenticated user are remembered.
     */
    public BeforeAuthentication beforeAuthentication(String name) {
        Identity known;
        try {
            known = rememberedIdentity(name, true);
        } catch (org.neo4j.graphdb.TransientTransactionFailureException unanswered) {
            return new BeforeAuthentication(null, true, storesNativePassword(name));
        }
        var identity = known != null ? known : identity(name, false);
        return new BeforeAuthentication(identity, known != null, identity != null && identity.nativeCredential());
    }

    /**
     * Whether a user of this name has a native password stored, read as the credential check itself reads the
     * user: without the policy lock, so also while a policy change is committing. It is no authority and admits
     * nobody; it only tells whether that check is about to hash a password.
     */
    private boolean storesNativePassword(String name) {
        if (system == null) throw new IllegalStateException("Native policy is not initialized");
        try (var tx = system.beginTx()) {
            var user = tx.findNode(USER, "name", name);
            return user != null && user.getProperty("credentials", null) instanceof String;
        } catch (org.neo4j.graphdb.NotFoundException dropped) {
            return false;
        }
    }

    public Identity identity(String name) {
        var known = rememberedIdentity(name, true);
        return known != null ? known : identity(name, true);
    }

    private Identity identity(String name, boolean remember) {
        if (system == null) throw new IllegalStateException("Native policy is not initialized");
        lifecycle.nativePolicyRead(name);
        try (var tx = system.beginTx()) {
            var state = tx.findNode(POLICY, "id", "native");
            if (state == null) throw new IllegalStateException("Required native security policy is missing");
            tx.acquireReadLock(state);
            var user = tx.findNode(USER, "name", name);
            if (user == null) return null;
            var identity = identity(user, name, state);
            if (remember) remember(new Authority(identity, null));
            return identity;
        }
    }

    private static Identity identity(Node user, String name, Node state) {
        return new Identity(
                (String) user.getProperty("id"),
                name,
                (String) user.getProperty("homeDatabase", null),
                (boolean) user.getProperty("suspended", false),
                (String) user.getProperty("dozerCredentialVersion", "initial"),
                ((Number) state.getProperty("revision")).longValue(),
                user.getProperty("credentials", null) instanceof String);
    }

    public String homeDatabase(String name, String fallback) {
        var identity = rememberedIdentity(name, false);
        if (identity == null) identity = identity(name, true);
        return identity == null || identity.home() == null ? fallback : identity.home();
    }

    /** @param unauthenticated whether {@code actor} names an origin that is not a user, such as startup */
    java.util.Map<String, Object> evidence(
            Transaction tx, long revision, String action, String actor, boolean unauthenticated, String[] targets) {
        var event = new java.util.LinkedHashMap<String, Object>();
        event.put("id", UUID.randomUUID().toString());
        event.put("revision", revision);
        event.put("action", action);
        event.put("actor", actor);
        event.put("targets", targets);
        event.put("timestamp", System.currentTimeMillis());
        event.put("outcome", "COMMITTED");
        PolicyAuditEvent.complete(event, tx, actor, unauthenticated, serverId);
        return event;
    }

    /**
     * An event of a start-up transaction (bootstrap or migration), made by no user: it reaches the security log
     * when that transaction has committed.
     */
    java.util.Map<String, Object> stage(Transaction tx, long revision, String action, String actor, String[] targets) {
        var event = evidence(tx, revision, action, actor, true, targets);
        staged.add(event);
        return event;
    }

    /**
     * A finding of a start-up transaction that the operator must act on or know of: when that transaction has
     * committed, the event reaches the security log as a warning and {@code message} the operator's log and the
     * debug log. It records no policy change and takes no revision of its own.
     */
    java.util.Map<String, Object> stageFinding(
            Transaction tx, long revision, String action, String actor, String[] targets, String message) {
        var event = evidence(tx, revision, action, actor, true, targets);
        stagedFindings.add(java.util.Map.entry(event, message));
        return event;
    }

    private void writeStaged() {
        for (var event : staged) evidenceLog.policy(event);
        staged.clear();
        for (var finding : stagedFindings) {
            evidenceLog.pending(finding.getKey());
            warn(finding.getValue());
        }
        stagedFindings.clear();
    }
    /**
     * External user auth provider links are authority: adding, changing or removing one publishes a policy
     * revision. Native links travel with the credential and user changes already recorded.
     */
    private static void captureExternalLinks(
            TransactionData data,
            RecordedChanges changes,
            java.util.Map<Node, String> deletedIds,
            Set<Node> linkedAuths) {
        var deletedProviders = new HashMap<Node, String>();
        for (var property : data.removedNodeProperties())
            if (property.key().equals("provider") && data.isDeleted(property.entity()))
                deletedProviders.put(property.entity(), (String) property.previouslyCommittedValue());
        for (var relationship : data.createdRelationships())
            if (relationship.isType(HAS_AUTH)
                    && !"native".equals(relationship.getEndNode().getProperty("provider", null))) {
                recordExternalLink(changes, (String) relationship.getStartNode().getProperty("id"));
                linkedAuths.add(relationship.getEndNode());
            }
        for (var relationship : data.deletedRelationships())
            if (relationship.isType(HAS_AUTH)) {
                var auth = relationship.getEndNode();
                String provider =
                        data.isDeleted(auth) ? deletedProviders.get(auth) : (String) auth.getProperty("provider", null);
                if ("native".equals(provider)) continue;
                var user = relationship.getStartNode();
                String id = data.isDeleted(user) ? deletedIds.get(user) : (String) user.getProperty("id");
                if (id == null)
                    throw new IllegalStateException("Removed auth provider link has no stable user identity");
                recordExternalLink(changes, id);
            }
        for (var property : data.assignedNodeProperties())
            if (!data.isDeleted(property.entity())
                    && property.entity().hasLabel(AUTH)
                    && !"native".equals(property.entity().getProperty("provider", null))
                    && !Objects.equals(property.value(), property.previouslyCommittedValue()))
                try (var owners = property.entity().getRelationships(Direction.INCOMING, HAS_AUTH)) {
                    linkedAuths.add(property.entity());
                    for (var owner : owners)
                        recordExternalLink(
                                changes, (String) owner.getStartNode().getProperty("id"));
                }
    }

    /** A role command reviewed an account an upgrade kept as an administrator: it left the unreviewed list. */
    private static void captureReviews(TransactionData data, RecordedChanges changes) {
        var changed = new HashMap<Node, Object>();
        for (var property : data.assignedNodeProperties())
            if (property.key().equals(SecurityMigration.UNREVIEWED)
                    && !data.isDeleted(property.entity())
                    && property.entity().hasLabel(POLICY))
                changed.put(property.entity(), property.previouslyCommittedValue());
        for (var property : data.removedNodeProperties())
            if (property.key().equals(SecurityMigration.UNREVIEWED)
                    && !data.isDeleted(property.entity())
                    && property.entity().hasLabel(POLICY))
                changed.put(property.entity(), property.previouslyCommittedValue());
        for (var change : changed.entrySet()) {
            if (!(change.getValue() instanceof String[] before)) continue;
            var remaining = SecurityMigration.unreviewed(change.getKey());
            for (var id : before)
                // A review changes no authority by itself; like a grant, it concerns the reviewed account only.
                if (!remaining.contains(id)) changes.record(SecurityMigration.ACTION_REVIEWED, id, Reach.user(id));
        }
    }

    /** A link decides which local user an external identity is: it concerns that user and every external one. */
    private static void recordExternalLink(RecordedChanges changes, String userId) {
        changes.record("EXTERNAL_AUTH_CHANGE", userId, Reach.user(userId), Reach.EXTERNAL);
    }

    /**
     * The refused change is rolled back, so the attempt is written to the security log: who tried, which actions,
     * and why it was refused.
     */
    private void recordRefusal(Transaction tx, SecurityContext context, Set<String> actions) {
        SecurityEvidenceLog.Correlation correlation = null;
        try {
            var kernel = ((org.neo4j.kernel.impl.coreapi.TransactionImpl) tx).kernelTransaction();
            correlation = SecurityEvidenceLog.Correlation.capture(kernel, "system");
        } catch (RuntimeException unavailable) {
            // The refusal is logged without its correlation.
        }
        evidenceLog.action(
                String.join(",", actions),
                "native-policy",
                SecurityEvidenceLog.REFUSED,
                LAST_ADMINISTRATOR_REASON,
                context,
                correlation);
    }

    /** @param reach whose open work the committed change ends */
    public record Publication(long revision, UUID originId, AuthorizationLease owner, Reach reach) {}

    /** What a policy transaction hands from before its commit to after it: its lease publication and its event. */
    public record Change(Publication publication, java.util.Map<String, Object> event) {}

    /**
     * Trusted code may update a privilege in place, detach its link or change a label without going
     * through an administration command. If no command accounted for such an edit, it still needs
     * the same publication as every other in-process policy commit, reaching everyone.
     */
    private static boolean directPolicyEdit(TransactionData data) {
        var labels = Set.of(POLICY, ROLE, USER, AUTH, NativeRolePolicy.PRIVILEGE);
        for (var label : data.assignedLabels()) if (labels.contains(label.label())) return true;
        for (var label : data.removedLabels()) if (labels.contains(label.label())) return true;
        for (var property : data.assignedNodeProperties())
            if (!data.isDeleted(property.entity()) && labels.stream().anyMatch(property.entity()::hasLabel))
                return true;
        for (var property : data.removedNodeProperties())
            if (!data.isDeleted(property.entity()) && labels.stream().anyMatch(property.entity()::hasLabel))
                return true;
        for (var link : data.createdRelationships())
            if (link.isType(NativeRolePolicy.HAS_PRIVILEGE) || link.isType(HAS_AUTH)) return true;
        for (var link : data.deletedRelationships())
            if (link.isType(NativeRolePolicy.HAS_PRIVILEGE) || link.isType(HAS_AUTH)) return true;
        return false;
    }

    public TransactionEventListener<Change> evidenceListener() {
        return new TransactionEventListenerAdapter<>() {
            @Override
            public Change beforeCommit(TransactionData data, Transaction tx, GraphDatabaseService db) {
                var actor = data.username();
                // Without a user the change comes from startup or, with authentication disabled, from any client.
                boolean unauthenticated = actor.isEmpty();
                // While the server runs with authentication enabled, a change without a user is in-process code's.
                boolean inProcess = unauthenticated && authenticationEnabled && system != null;
                // The kernel's own transactions (token indexes at database start) have no transaction facade.
                if (unauthenticated && tx == null) return null;
                // A plan applied at start-up to an initialized policy stages its own events.
                if (unauthenticated && system == null && startupChange) return null;
                var context = ((org.neo4j.kernel.impl.coreapi.TransactionImpl) tx)
                        .kernelTransaction()
                        .securityContext();
                // No client has an empty user name. A leased context without one is not in-process code.
                if (inProcess && context instanceof LeasedSecurityContext)
                    throw new IllegalStateException(
                            "A client's security context without a user name cannot change the security policy");
                Publication publication = null;
                try (var internal = ((org.neo4j.kernel.impl.coreapi.TransactionImpl) tx)
                        .kernelTransaction()
                        .overrideWith(org.neo4j.internal.kernel.api.security.SecurityContext.AUTH_DISABLED)) {
                    // What changed and whose authority it can reduce; see the cases below and in the role policy.
                    var changes = new RecordedChanges();
                    var credentialsChanged = new HashSet<Node>();
                    for (var node : data.createdNodes()) {
                        // At start-up the policy's own initialization and migration stage their own events.
                        if (unauthenticated && system == null && node.hasLabel(POLICY)) return null;
                        if (node.hasLabel(USER)) {
                            var id = (String) node.getProperty("id");
                            changes.record("CREATE_USER", id, Reach.user(id));
                        }
                    }
                    for (var property : data.assignedNodeProperties()) {
                        if (!data.isDeleted(property.entity())
                                && property.entity().hasLabel(USER)) {
                            var id = (String) property.entity().getProperty("id");
                            // No command rewrites a user's identifier, and leases know the user by it: a rewrite
                            // has no known reach, so it reaches everyone. Any other change of a user, its own password
                            // change included, ends that user's work.
                            if (property.key().equals("id")
                                    && property.previouslyCommittedValue() != null
                                    && !Objects.equals(property.value(), property.previouslyCommittedValue()))
                                changes.record(ACTION_NATIVE_USER_CHANGE, id);
                            else changes.record(ACTION_NATIVE_USER_CHANGE, id, Reach.user(id));
                            if ((property.key().equals("credentials")
                                            || property.key().equals("passwordChangeRequired"))
                                    && !Objects.equals(property.value(), property.previouslyCommittedValue()))
                                credentialsChanged.add(property.entity());
                        }
                    }
                    var deletedIds = new HashMap<Node, String>();
                    var dropped = new HashSet<String>();
                    for (var property : data.removedNodeProperties()) {
                        if (data.isDeleted(property.entity())) {
                            if (property.key().equals("id"))
                                deletedIds.put(property.entity(), (String) property.previouslyCommittedValue());
                        } else if (property.entity().hasLabel(USER)) {
                            // A user whose identifier was removed has none to read, and the change fails here.
                            var id = (String) property.entity().getProperty("id");
                            changes.record(ACTION_NATIVE_USER_CHANGE, id, Reach.user(id));
                            if (property.key().equals("credentials")
                                    || property.key().equals("passwordChangeRequired"))
                                credentialsChanged.add(property.entity());
                        }
                    }
                    for (var label : data.removedLabels()) {
                        if (label.label().equals(USER) && data.isDeleted(label.node())) {
                            var id = deletedIds.get(label.node());
                            if (id == null)
                                throw new IllegalStateException("Deleted native principal has no stable identity");
                            changes.record(ACTION_DROP_USER, id, Reach.user(id));
                            dropped.add(id);
                        }
                    }
                    for (var relationship : data.createdRelationships()) {
                        if (relationship.isType(MEMBER)) {
                            var member = (String) relationship.getStartNode().getProperty("id");
                            // A granted role can carry denies, so the grant ends the grantee's work. The role's
                            // other holders keep exactly the authority they had.
                            changes.record(
                                    "GRANT_ROLE",
                                    List.of(member, (String)
                                            relationship.getEndNode().getProperty("id")),
                                    List.of(Reach.user(member)));
                        }
                    }
                    var linkedAuths = new HashSet<Node>();
                    captureExternalLinks(data, changes, deletedIds, linkedAuths);
                    NativeRolePolicy.captureChanges(data, changes, deletedIds);
                    captureReviews(data, changes);
                    if (inProcess && changes.actions().isEmpty() && directPolicyEdit(data))
                        changes.record("DIRECT_POLICY_CHANGE", "native-policy");
                    var actions = changes.actions();
                    var targets = changes.targets();
                    if (actions.isEmpty()) return null;
                    var state = tx.findNode(POLICY, "id", "native");
                    // An installation created with authentication disabled has no policy, so no revision, yet.
                    if (unauthenticated && !inProcess && state == null) {
                        // Start-up creates the first user in process; only a client's change is an event here.
                        if (authenticationEnabled
                                || context.connectionInfo()
                                        == org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo
                                                .EMBEDDED_CONNECTION) return null;
                        var event = evidence(
                                tx,
                                -1,
                                String.join(",", actions),
                                AUTHENTICATION_DISABLED_ACTOR,
                                true,
                                targets.toArray(String[]::new));
                        PolicyAuditEvent.attribute(event, tx, context, AUTHENTICATION_DISABLED_ACTOR, true);
                        PolicyAuditEvent.describeChanges(event, data);
                        return new Change(null, event);
                    }
                    // Once serving authenticated requests, even trusted code must preserve the policy state.
                    if (state == null)
                        throw new IllegalStateException(
                                "Required native security policy is missing; policy change refused");
                    for (var user : credentialsChanged)
                        user.setProperty(
                                "dozerCredentialVersion", UUID.randomUUID().toString());
                    if (!unauthenticated) {
                        if (!(context instanceof LeasedSecurityContext leasedContext) || leasedContext.lease() == null)
                            throw new IllegalStateException("Policy mutation requires an admitted security origin");
                        publication = reservePublication(leasedContext.lease(), changes.reach());
                    } else if (inProcess) {
                        publication = reserveInProcessPublication();
                    }
                    tx.acquireWriteLock(state);
                    if (detect(tx) != Status.CURRENT)
                        throw new IllegalStateException(
                                "Unsupported DozerDB security policy schema; policy change refused");
                    // Dropping an account an upgrade kept as an administrator ends its review.
                    for (var id : dropped)
                        if (SecurityMigration.reviewed(state, id))
                            changes.record(SecurityMigration.ACTION_REVIEWED, id, Reach.user(id));
                    // A link an administrator sets is this installation's own, also one another edition stored before.
                    for (var auth : linkedAuths)
                        if (!data.isDeleted(auth)
                                && auth.getProperty("provider", null) instanceof String provider
                                && auth.getProperty("id", null) instanceof String id)
                            SecurityMigration.linkSet(state, provider, id);
                    // Policy commits are serialized by the lock above, so the check sees every earlier change.
                    if (!unauthenticated
                            && nativeAuthentication
                            && AdministratorGuard.mayRemoveAdministrator(actions)
                            && !AdministratorGuard.administratorRemains(tx)) {
                        boolean before;
                        try (var committed = db.beginTx()) {
                            before = AdministratorGuard.administratorRemains(committed);
                        }
                        // A store that already has no such administrator is not made worse by this change.
                        if (before) {
                            recordRefusal(tx, context, actions);
                            throw new LastAdministratorRefused();
                        }
                    }
                    long revision = ((Number) state.getProperty("revision")).longValue() + 1;
                    if (publication != null && revision != publication.revision())
                        throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
                    if (unauthenticated)
                        actor = inProcess
                                ? IN_PROCESS_ACTOR
                                : authenticationEnabled ? BOOTSTRAP_ACTOR : AUTHENTICATION_DISABLED_ACTOR;
                    var event = evidence(
                            tx,
                            revision,
                            String.join(",", actions),
                            actor,
                            unauthenticated,
                            targets.toArray(String[]::new));
                    PolicyAuditEvent.attribute(event, tx, context, actor, unauthenticated);
                    PolicyAuditEvent.describeChanges(event, data);
                    state.setProperty("revision", revision);
                    return new Change(publication, event);
                } catch (RuntimeException | Error failure) {
                    if (publication != null) publicationRolledBack(publication);
                    throw failure;
                }
            }

            @Override
            public void afterCommit(TransactionData data, Change change, GraphDatabaseService db) {
                if (change == null) return;
                try {
                    if (change.publication() != null) publish(change.publication());
                } finally {
                    evidenceLog.policy(change.event());
                }
            }

            @Override
            public void afterRollback(TransactionData data, Change change, GraphDatabaseService db) {
                if (change != null && change.publication() != null) publicationRolledBack(change.publication());
            }
        };
    }
}
