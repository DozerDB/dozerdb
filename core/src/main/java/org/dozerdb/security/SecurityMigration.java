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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.neo4j.dbms.database.ComponentVersion;
import org.neo4j.dbms.database.SystemGraphComponent;
import org.neo4j.graphdb.Direction;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.graphdb.Transaction;
import org.neo4j.logging.InternalLog;
import org.neo4j.server.security.systemgraph.versions.KnownCommunitySecurityComponentVersion;

/**
 * Conversion of an existing installation's native identities into enforced roles. Earlier releases gave every
 * authenticated native user unrestricted access. By default the first start with enforced roles keeps that access:
 * each active account with a native password becomes an administrator, is named in a warning at every start, and
 * stays listed until an operator reviews it. No account gains authority it did not have. A stored suspension and a
 * stored home database, which those releases did not act on, take effect, and the conversion names each such account
 * once. Security records another
 * edition stored in the system database (roles, privileges, authentication rules, tags, external links) are ignored
 * and left unchanged, and named by kind and count at every start. In the hardened profile nothing is converted
 * without an operator-reviewed plan, such records refuse the conversion, and a policy with unreviewed accounts does
 * not start; in either profile a plan narrows access in one reviewed step. The plan follows the local file handoff
 * convention of {@code auth.ini}: the server writes a preflight report beside the native auth store and consumes an
 * operator-written plan at the next startup. There is no network entry point and no authentication bypass.
 */
public final class SecurityMigration {
    public static final String PLAN_FILE = "dozerdb-security-migration.json";
    public static final String REPORT_FILE = "dozerdb-security-preflight.json";
    static final String PLAN_FORMAT = "dozerdb-security-migration/1";
    static final String REPORT_FORMAT = "dozerdb-security-preflight/1";
    static final String ACTOR = "local-migration";
    /** Who the access kept by an upgrade, and its reminders, are attributed to. */
    static final String UPGRADE_ACTOR = "local-upgrade";

    static final String ACTION_KEEP_ACCESS = "UPGRADE_GRANT_ADMIN";
    static final String ACTION_KEEP_POLICY = "UPGRADE_POLICY";
    static final String ACTION_UNREVIEWED = "UPGRADE_ACCESS_UNREVIEWED";
    static final String ACTION_REVIEWED = "UPGRADE_ACCESS_REVIEWED";
    static final String KEPT_ACCESS_REASON = "UPGRADE_KEPT_ACCESS";
    static final String REVIEW_PENDING = "REVIEW_PENDING";
    /**
     * On the policy state record: the stable IDs of the accounts an upgrade made administrators and no operator
     * has reviewed yet.
     */
    static final String UNREVIEWED = "upgradeAccess";
    /**
     * On the policy state record: digests of the external authentication links another edition stored, which link no
     * identity until an administrator sets them again.
     */
    static final String IGNORED_LINKS = "ignoredAuthLinks";

    static final String ACTION_IGNORED = "UPGRADE_IGNORED_STORED_POLICY";
    /** A stored suspension the conversion keeps, which releases before role enforcement did not enforce. */
    static final String ACTION_SUSPENSION_ENFORCED = "UPGRADE_SUSPENSION_ENFORCED";
    /** A stored home database, which releases before role enforcement did not use. */
    static final String ACTION_HOME_APPLIED = "UPGRADE_HOME_DATABASE_APPLIED";

    static final String IN_EFFECT = "IN_EFFECT";
    static final String STORED_REASON = "STORED_BEFORE_ENFORCEMENT";
    static final String IGNORED = "IGNORED";
    static final String IGNORED_REASON = "STORED_POLICY_FROM_ANOTHER_EDITION";

    private static final String ADMIN = "admin";
    static final String REQUIRED = "Explicit native user-to-role migration is required before serving workloads.";
    // Neo4j 5.26 Community names none of these; a store written by another edition may still hold them.
    private static final String USER_TAGS = "tags";
    private static final Label AUTH_RULE = Label.label("AuthRule");
    private static final RelationshipType HAS_ROLE = RelationshipType.withName("HAS_ROLE");
    private static final List<String> ROLES = List.of("reader", "editor", "publisher", "architect", "admin");
    private static final Set<String> PLAN_KEYS =
            Set.of("format", "installation", "inventory", "recoveryAdministrator", "identities");
    /**
     * Strict, bounded JSON for the plan and the report: a key repeated at any depth is refused, so a reviewer can
     * never approve one entry while the server applies another.
     */
    private static final ObjectMapper JSON = StrictJson.mapper();

    /** Deterministic failure and process-crash boundary for approved persistence tests; never a procedure seam. */
    public interface Barrier {
        Barrier NONE = phase -> {};

        void reached(Phase phase);
    }

    public enum Phase {
        /** Every conversion change is staged in the uncommitted system transaction. */
        STAGED,
        /** The conversion transaction committed; the server has not yet admitted any workload. */
        COMMITTED
    }

    enum Disposition {
        ROLES,
        PUBLIC_ONLY,
        SUSPENDED
    }

    record Identity(
            String id,
            String name,
            boolean suspended,
            boolean passwordChangeRequired,
            String home,
            boolean nativeCredential,
            List<String> roles,
            boolean unreviewed) {
        boolean eligibleRecoveryAdministrator() {
            return !suspended && nativeCredential;
        }
    }

    /**
     * @param incompatible every item that stops a conversion, in inventory order
     * @param foreign the items of {@code incompatible} that are security records another edition stored: the default
     *     profile ignores them, and so does a plan for an installation that already has a role policy
     * @param converted whether the installation already has a role policy
     */
    record Inventory(
            List<Identity> identities,
            List<String> incompatible,
            List<String> foreign,
            String fingerprint,
            boolean converted) {
        /** The items that refuse a conversion or a plan in this profile. */
        List<String> refusing(boolean hardened) {
            if (hardened && !converted) return incompatible;
            return incompatible.stream().filter(item -> !foreign.contains(item)).toList();
        }

        /** The records from another edition this profile ignores. */
        List<String> ignored(boolean hardened) {
            var refusing = refusing(hardened);
            return foreign.stream().filter(item -> !refusing.contains(item)).toList();
        }
    }

    record Assignment(Identity identity, Disposition disposition, List<String> roles) {}

    record Plan(String digest, String recoveryAdministrator, List<Assignment> assignments) {}

    private final Path directory;
    private final Barrier barrier;
    private final InternalLog log;
    private final boolean hardened;

    /** @param hardened whether {@code dbms.security.hardened} is enabled */
    public SecurityMigration(Path directory, Barrier barrier, InternalLog log, boolean hardened) {
        this.directory = directory;
        this.barrier = barrier;
        this.log = log;
        this.hardened = hardened;
    }

    Path planFile() {
        return directory.resolve(PLAN_FILE);
    }

    Path reportFile() {
        return directory.resolve(REPORT_FILE);
    }

    /** A plan is only an upgrade input: it never alters a policy that is already initialized. */
    void initializedPolicy(Node state) {
        if (!Files.exists(planFile())) return;
        String applied = (String) state.getProperty("migrationPlan", null);
        if (applied != null && applied.equals(digest(read(planFile()))))
            log.info("DozerDB security migration plan %s was already applied; it may be removed.", planFile());
        else
            log.warn(
                    "Ignoring DozerDB security migration plan %s: the security policy is already initialized and a"
                            + " plan never changes it. Use administration commands and remove the file.",
                    planFile());
    }

    /**
     * Converts the legacy identities inside {@code tx} or refuses with an actionable diagnostic. On refusal the
     * transaction is left uncommitted, so the system graph is unchanged.
     */
    long convert(Transaction tx, NativePolicy policy, String installation) {
        var inventory = inventory(tx);
        writeReport(inventory, installation);
        var refusing = inventory.refusing(hardened);
        if (!planPresent())
            throw new IllegalStateException(REQUIRED
                    + (refusing.isEmpty()
                            ? ""
                            : " This installation holds state that cannot be converted automatically: "
                                    + String.join("; ", refusing) + ".")
                    + " Review the preflight report " + reportFile()
                    + ", then write a reviewed migration plan to " + planFile() + " and restart.");
        var plan = reviewedPlan(inventory, installation, REQUIRED);
        long revision = apply(tx, policy, null, inventory, plan, installation);
        ignoreStoredLinks(tx);
        nameStoredState(tx, policy, inventory, revision, plan);
        return revision;
    }

    boolean planPresent() {
        return Files.exists(planFile());
    }

    private Plan reviewedPlan(Inventory inventory, String installation, String refusal) {
        var problems = new ArrayList<String>();
        var plan = validate(read(planFile()), inventory, installation, problems, hardened);
        if (!problems.isEmpty())
            throw new IllegalStateException(refusal + " The migration plan " + planFile()
                    + " was refused and nothing was converted: " + String.join("; ", problems)
                    + ". See the preflight report " + reportFile() + ".");
        return plan;
    }

    /**
     * Keeps the access an earlier release gave: inside {@code tx}, every active account with a native password
     * becomes a member of the built-in {@code admin} role and is recorded as not yet reviewed. A suspended account
     * and an account that could not log in get nothing, and no account's status or credential is changed.
     */
    long keepAccess(Transaction tx, NativePolicy policy, String installation) {
        var legacy = inventory(tx);
        // Security records another edition stored are ignored here: they are neither converted nor removed.
        var refusing = legacy.refusing(false);
        if (!refusing.isEmpty()) {
            writeReport(legacy, installation);
            throw new IllegalStateException(REQUIRED + " This installation holds state that cannot be converted"
                    + " automatically: " + String.join("; ", refusing) + ". See the preflight report "
                    + reportFile() + ".");
        }
        var kept = legacy.identities().stream()
                .filter(identity -> !identity.suspended() && identity.nativeCredential())
                .toList();
        // One security log event per administrator kept plus the completion event, revisions 1 to n.
        long revisions = kept.size() + 1L;
        var state = NativePolicy.createState(tx, revisions);
        var admin = NativeRolePolicy.initializeBuiltins(tx);
        String adminId = (String) admin.getProperty("id");
        long revision = 0;
        for (var identity : kept) {
            user(tx, identity).createRelationshipTo(admin, NativePolicy.MEMBER);
            var event = policy.stage(
                    tx, ++revision, ACTION_KEEP_ACCESS, UPGRADE_ACTOR, new String[] {identity.id(), adminId});
            event.put("reason", KEPT_ACCESS_REASON);
            event.put("account", PolicyAuditEvent.safe(identity.name()));
            event.put("changes", new String[] {
                "userId=" + identity.id() + " name=" + PolicyAuditEvent.safe(identity.name()) + " roles=" + ADMIN
            });
        }
        state.setProperty(UNREVIEWED, kept.stream().map(Identity::id).toArray(String[]::new));
        ignoreStoredLinks(tx);
        var event = policy.stage(tx, ++revision, ACTION_KEEP_POLICY, UPGRADE_ACTOR, new String[0]);
        event.put("reason", KEPT_ACCESS_REASON);
        event.put("changes", new String[] {
            "installation=" + installation, "identities=" + legacy.identities().size(), "administrators=" + kept.size()
        });
        writeReport(inventory(tx), installation);
        nameStoredState(tx, policy, legacy, revision, null);
        log.info(
                "DozerDB upgrade staged: %d of %d existing accounts keep their access as administrators, revision"
                        + " %d",
                kept.size(), legacy.identities().size(), revision);
        return revision;
    }

    /**
     * Names, once, what the conversion found stored and what takes effect from now on. Releases before role
     * enforcement accepted {@code ALTER USER ... SET STATUS SUSPENDED} and {@code SET HOME DATABASE} and stored
     * them without acting on either: a suspended account kept logging in, and a session that named no database
     * opened the default database. The conversion changes neither value, so the account stays suspended and the
     * home database applies. Each such account gets one security log entry and one warning in the operator's log
     * and the debug log, written when the conversion has committed, with the command that undoes it. A reviewed
     * {@code plan} may have given a suspended account roles; the warning then names them instead of saying that the
     * account has none.
     */
    private static void nameStoredState(
            Transaction tx, NativePolicy policy, Inventory stored, long revision, Plan plan) {
        for (var identity : stored.identities()) {
            String name = PolicyAuditEvent.safe(identity.name());
            if (identity.suspended()) {
                var roles = plan == null
                        ? List.<String>of()
                        : plan.assignments().stream()
                                .filter(assignment -> assignment.identity().equals(identity))
                                .flatMap(assignment -> assignment.roles().stream())
                                .toList();
                String held = roles.isEmpty()
                        ? "the upgrade gave it no role"
                        : "it holds the roles the migration plan gave it (" + String.join(", ", roles) + ")";
                String remedy = roles.isEmpty()
                        ? "ALTER USER <name> SET STATUS ACTIVE and grants it a role with GRANT ROLE"
                        : "ALTER USER <name> SET STATUS ACTIVE";
                var event = policy.stageFinding(
                        tx,
                        revision,
                        ACTION_SUSPENSION_ENFORCED,
                        UPGRADE_ACTOR,
                        new String[] {identity.id()},
                        "Account '" + name + "' is stored as suspended and stays suspended: it cannot log in and "
                                + held + ". DozerDB releases before 2.0.0 stored a suspension"
                                + " without enforcing it, so this account may have been in use until now. If it"
                                + " must keep working, an administrator re-enables it with " + remedy
                                + ". This warning is written once, at the upgrade.");
                event.put("outcome", IN_EFFECT);
                event.put("reason", STORED_REASON);
                event.put("account", name);
                event.put("changes", new String[] {"userId=" + identity.id() + " name=" + name + " suspended=true"});
            }
            if (identity.home() != null) {
                String home = PolicyAuditEvent.safe(identity.home());
                var event = policy.stageFinding(
                        tx,
                        revision,
                        ACTION_HOME_APPLIED,
                        UPGRADE_ACTOR,
                        new String[] {identity.id()},
                        "Account '" + name + "' has the stored home database '" + home + "', which now takes"
                                + " effect: a session of this account that names no database opens '" + home
                                + "' once that database exists. DozerDB releases before 2.0.0 stored a home database"
                                + " without using it, and"
                                + " such a session opened the default database. An administrator restores that"
                                + " with ALTER USER <name> REMOVE HOME DATABASE. This warning is written once, at"
                                + " the upgrade.");
                event.put("outcome", IN_EFFECT);
                event.put("reason", STORED_REASON);
                event.put("account", name);
                event.put("homeDatabase", home);
                event.put("changes", new String[] {"userId=" + identity.id() + " name=" + name + " homeDatabase=" + home
                });
            }
        }
    }

    /** The accounts of {@code state} an upgrade made administrators and no operator has reviewed yet. */
    static List<String> unreviewed(Node state) {
        return List.of((String[]) state.getProperty(UNREVIEWED, new String[0]));
    }

    /** Records that an operator reviewed {@code userId}; returns whether it was still listed. */
    static boolean reviewed(Node state, String userId) {
        var pending = new ArrayList<>(unreviewed(state));
        if (!pending.remove(userId)) return false;
        if (pending.isEmpty()) state.removeProperty(UNREVIEWED);
        else state.setProperty(UNREVIEWED, pending.toArray(String[]::new));
        return true;
    }

    /**
     * Records, on the new policy state, every external authentication link the system database already holds. Such
     * a link was stored before the security policy existed, by another edition or by this release while
     * authentication was disabled (the two cannot be told apart). It is left in place and links no external identity
     * until an administrator sets it again.
     */
    private static void ignoreStoredLinks(Transaction tx) {
        var state = tx.findNode(NativePolicy.POLICY, "id", "native");
        var keys = new java.util.TreeSet<String>();
        try (var auths = tx.findNodes(NativePolicy.AUTH)) {
            while (auths.hasNext()) {
                var auth = auths.next();
                var provider = auth.getProperty(KnownCommunitySecurityComponentVersion.AUTH_PROVIDER, null);
                var id = auth.getProperty(KnownCommunitySecurityComponentVersion.AUTH_ID, null);
                if (provider instanceof String p && id instanceof String i && !"native".equals(p))
                    keys.add(linkKey(p, i));
            }
        }
        if (!keys.isEmpty()) state.setProperty(IGNORED_LINKS, keys.toArray(String[]::new));
    }

    /** A digest of an external link, so the state record holds no further copy of the provider's identifier. */
    private static String linkKey(String provider, String id) {
        return digest((provider + '\0' + id).getBytes(StandardCharsets.UTF_8));
    }

    /** Whether the external link {@code provider}/{@code id} is one another edition stored and nobody set since. */
    static boolean ignoredLink(Node state, String provider, String id) {
        var keys = (String[]) state.getProperty(IGNORED_LINKS, null);
        return keys != null && List.of(keys).contains(linkKey(provider, id));
    }

    /** An administrator set the external link {@code provider}/{@code id}: it is this installation's own from now. */
    static void linkSet(Node state, String provider, String id) {
        var keys = (String[]) state.getProperty(IGNORED_LINKS, null);
        if (keys == null) return;
        var remaining = new ArrayList<>(List.of(keys));
        if (!remaining.remove(linkKey(provider, id))) return;
        if (remaining.isEmpty()) state.removeProperty(IGNORED_LINKS);
        else state.setProperty(IGNORED_LINKS, remaining.toArray(String[]::new));
    }

    /**
     * The security records another edition stored that this installation ignores, by kind and count: only kinds
     * that are present, and never a name, identifier or value. Empty when there are none.
     */
    static Map<String, Long> storedPolicyFromAnotherEdition(Transaction tx, Node state) {
        long roles = 0;
        long memberships = 0;
        long privileges = 0;
        try (var nodes = tx.findNodes(KnownCommunitySecurityComponentVersion.ROLE_LABEL)) {
            while (nodes.hasNext()) {
                var role = nodes.next();
                roles++;
                try (var relationships = role.getRelationships()) {
                    for (var relationship : relationships)
                        if (relationship.isType(HAS_ROLE)) memberships++;
                        else privileges++;
                }
            }
        }
        long version = 0;
        try (var versions = tx.findNodes(SystemGraphComponent.VERSION_LABEL)) {
            while (versions.hasNext())
                if (versions.next().hasProperty(ComponentVersion.SECURITY_PRIVILEGE_COMPONENT.name())) version = 1;
        }
        long tagged = 0;
        try (var users = tx.findNodes(NativePolicy.USER)) {
            while (users.hasNext()) if (users.next().hasProperty(USER_TAGS)) tagged++;
        }
        long links = 0;
        try (var auths = tx.findNodes(NativePolicy.AUTH)) {
            while (auths.hasNext()) {
                var auth = auths.next();
                if (auth.getProperty(KnownCommunitySecurityComponentVersion.AUTH_PROVIDER, null) instanceof String p
                        && auth.getProperty(KnownCommunitySecurityComponentVersion.AUTH_ID, null) instanceof String i
                        && ignoredLink(state, p, i)) links++;
            }
        }
        var counts = new LinkedHashMap<String, Long>();
        counts.put("roleRecords", roles);
        counts.put("roleMemberships", memberships);
        counts.put("rolePrivilegeLinks", privileges);
        counts.put("privilegePolicyVersion", version);
        counts.put("authenticationRules", count(tx, AUTH_RULE));
        counts.put("taggedAccounts", tagged);
        counts.put("externalAuthLinks", links);
        counts.values().removeIf(value -> value == 0);
        return counts;
    }

    /** The counts of {@link #storedPolicyFromAnotherEdition} in words, for the operator's log. */
    static String describe(Map<String, Long> counts) {
        var words = new ArrayList<String>();
        for (var entry : counts.entrySet()) {
            long n = entry.getValue();
            words.add(
                    switch (entry.getKey()) {
                        case "roleRecords" -> n + " role record(s)";
                        case "roleMemberships" -> n + " role membership(s)";
                        case "rolePrivilegeLinks" -> n + " privilege link(s) from role records";
                        case "privilegePolicyVersion" -> "a stored privilege policy version";
                        case "authenticationRules" -> n + " authentication rule(s)";
                        case "taggedAccounts" -> n + " tagged account(s)";
                        case "externalAuthLinks" -> n
                                + " external authentication link(s) stored before the security policy existed";
                        default -> n + " " + entry.getKey();
                    });
        }
        return String.join(", ", words);
    }

    /**
     * The refusal of a hardened start on a policy whose accounts an upgrade kept as administrators are not all
     * reviewed, naming each of them and both ways forward.
     */
    IllegalStateException unreviewedInHardenedProfile(Transaction tx, Node state) {
        var names = new java.util.TreeSet<String>();
        for (var id : unreviewed(state)) {
            var user = tx.findNode(NativePolicy.USER, KnownCommunitySecurityComponentVersion.USER_ID, id);
            if (user != null)
                names.add("'"
                        + PolicyAuditEvent.safe(
                                (String) user.getProperty(KnownCommunitySecurityComponentVersion.USER_NAME))
                        + "'");
        }
        return new IllegalStateException("The hardened profile (dbms.security.hardened=true) does not start while"
                + " accounts that the upgrade to enforced roles kept as administrators are unreviewed: "
                + String.join(", ", names) + ". Either write a reviewed migration plan to " + planFile()
                + " from the preflight report " + reportFile() + " and restart, or start in the default profile"
                + " (dbms.security.hardened=false), review each of these accounts with GRANT ROLE or REVOKE ROLE"
                + " (or remove it with DROP USER), and then enable dbms.security.hardened again.");
    }

    /**
     * A start of a policy that still lists unreviewed accounts: writes the current preflight report and, when a
     * plan is present, applies it inside {@code tx} or refuses with every problem. Returns whether a plan was
     * applied.
     */
    boolean narrow(Transaction tx, NativePolicy policy, Node state, String installation) {
        var inventory = inventory(tx);
        writeReport(inventory, installation);
        if (!planPresent()) return false;
        var plan = reviewedPlan(
                inventory, installation, "The security migration plan cannot be applied and startup is refused.");
        apply(tx, policy, state, inventory, plan, installation);
        return true;
    }

    private static Node user(Transaction tx, Identity identity) {
        var user = tx.findNode(NativePolicy.USER, KnownCommunitySecurityComponentVersion.USER_NAME, identity.name());
        if (user == null || !identity.id().equals(user.getProperty(KnownCommunitySecurityComponentVersion.USER_ID)))
            throw new IllegalStateException(REQUIRED + " The inventory changed during conversion.");
        return user;
    }

    void reached(Phase phase) {
        barrier.reached(phase);
    }

    static Inventory inventory(Transaction tx) {
        var identities = new ArrayList<Identity>();
        var incompatible = new ArrayList<String>();
        // Security records another edition stored; each is also an incompatible item, in inventory order.
        var foreign = new ArrayList<String>();
        java.util.function.Consumer<String> stored = item -> {
            incompatible.add(item);
            foreign.add(item);
        };
        var byName = new TreeMap<String, Node>();
        var state = tx.findNode(NativePolicy.POLICY, "id", "native");
        var pending = state == null ? List.<String>of() : unreviewed(state);
        tx.findNodes(NativePolicy.USER)
                .forEachRemaining(user ->
                        byName.put((String) user.getProperty(KnownCommunitySecurityComponentVersion.USER_NAME), user));
        for (var user : byName.values()) {
            String name = (String) user.getProperty(KnownCommunitySecurityComponentVersion.USER_NAME);
            String id = (String) user.getProperty(KnownCommunitySecurityComponentVersion.USER_ID);
            var roles = new java.util.TreeSet<String>();
            try (var memberships = user.getRelationships(Direction.OUTGOING, NativePolicy.MEMBER)) {
                for (var membership : memberships)
                    roles.add((String) membership.getEndNode().getProperty("name"));
            }
            identities.add(new Identity(
                    id,
                    name,
                    (boolean) user.getProperty(KnownCommunitySecurityComponentVersion.USER_SUSPENDED, false),
                    (boolean) user.getProperty(KnownCommunitySecurityComponentVersion.USER_EXPIRED, false),
                    (String) user.getProperty(KnownCommunitySecurityComponentVersion.USER_HOME_DB, null),
                    user.hasProperty(KnownCommunitySecurityComponentVersion.USER_CREDENTIALS),
                    List.copyOf(roles),
                    pending.contains(id)));
            if (user.hasProperty(USER_TAGS))
                stored.accept("user '" + PolicyAuditEvent.safe(name) + "' carries tags, which are not supported");
            try (var bindings = user.getRelationships(KnownCommunitySecurityComponentVersion.HAS_AUTH)) {
                for (var binding : bindings) {
                    var auth = binding.getOtherNode(user);
                    var provider = auth.getProperty(KnownCommunitySecurityComponentVersion.AUTH_PROVIDER, "unknown");
                    // Once a policy exists, a link an administrator set here is this installation's own.
                    boolean own = state != null
                            && !(provider instanceof String p
                                    && auth.getProperty(KnownCommunitySecurityComponentVersion.AUTH_ID, null)
                                            instanceof String i
                                    && ignoredLink(state, p, i));
                    if (!"native".equals(provider) && !own)
                        stored.accept("user '" + PolicyAuditEvent.safe(name)
                                + "' has an external authentication binding for provider '"
                                + PolicyAuditEvent.safe(String.valueOf(provider)) + "'");
                }
            }
        }
        long roles = count(tx, KnownCommunitySecurityComponentVersion.ROLE_LABEL);
        boolean privilegeVersion = false;
        try (var versions = tx.findNodes(SystemGraphComponent.VERSION_LABEL)) {
            while (versions.hasNext())
                privilegeVersion |= versions.next().hasProperty(ComponentVersion.SECURITY_PRIVILEGE_COMPONENT.name());
        }
        if (roles > 0 || privilegeVersion)
            stored.accept("stored role and privilege policy from another edition is present (" + roles
                    + " role records); DozerDB does not convert stored Enterprise policy. Replay its exported"
                    + " commands after migration instead");
        long rules = count(tx, AUTH_RULE);
        if (rules > 0) stored.accept(rules + " authentication rules are present, which are not supported");
        if (state == null
                && count(tx, NativePolicy.ROLE)
                                + count(tx, NativePolicy.EVIDENCE)
                                + count(tx, NativeRolePolicy.PRIVILEGE)
                        > 0)
            incompatible.add("DozerDB policy records exist without a policy state record; restore the system"
                    + " database backup taken before the incomplete change");
        var canonical = new StringBuilder("inventory/1\n");
        for (var identity : identities)
            canonical
                    .append(identity.id())
                    .append('\0')
                    .append(identity.name())
                    .append('\0')
                    .append(identity.suspended())
                    .append('\0')
                    .append(identity.passwordChangeRequired())
                    .append('\0')
                    .append(identity.home())
                    .append('\0')
                    .append(identity.nativeCredential())
                    .append('\n');
        for (var item : incompatible) canonical.append(item).append('\n');
        // A converted installation is reviewed with its memberships: a role change makes an earlier plan stale.
        if (state != null) {
            canonical.append("roles/1\n");
            for (var identity : identities)
                canonical
                        .append(identity.id())
                        .append('\0')
                        .append(String.join(",", identity.roles()))
                        .append('\0')
                        .append(identity.unreviewed())
                        .append('\n');
        }
        return new Inventory(
                List.copyOf(identities),
                List.copyOf(incompatible),
                List.copyOf(foreign),
                digest(canonical.toString().getBytes(StandardCharsets.UTF_8)),
                state != null);
    }

    private static long count(Transaction tx, Label label) {
        try (var nodes = tx.findNodes(label)) {
            return nodes.stream().count();
        }
    }

    private void writeReport(Inventory inventory, String installation) {
        var report = new LinkedHashMap<String, Object>();
        report.put("format", REPORT_FORMAT);
        report.put("generatedAt", Instant.now().toString());
        report.put("installation", installation);
        report.put("inventory", inventory.fingerprint());
        report.put("planFile", planFile().toString());
        var identities = new ArrayList<Map<String, Object>>();
        var template = new LinkedHashMap<String, Object>();
        for (var identity : inventory.identities()) {
            var row = new LinkedHashMap<String, Object>();
            row.put("name", identity.name());
            row.put("id", identity.id());
            // Before conversion, Community-backed authentication gives every authenticated native user
            // unrestricted access; afterwards an account has the roles listed.
            row.put(
                    "currentAuthority",
                    identity.suspended() ? "NONE_SUSPENDED" : inventory.converted() ? "ROLES" : "FULL");
            row.put("currentRoles", identity.roles());
            row.put("keptByUpgradeUnreviewed", identity.unreviewed());
            row.put("suspended", identity.suspended());
            row.put("passwordChangeRequired", identity.passwordChangeRequired());
            row.put("homeDatabase", identity.home());
            row.put("nativeCredential", identity.nativeCredential());
            row.put("eligibleRecoveryAdministrator", identity.eligibleRecoveryAdministrator());
            identities.add(row);
            template.put(identity.name(), Map.of("disposition", "REVIEW_REQUIRED"));
        }
        report.put("identities", identities);
        report.put("incompatible", inventory.refusing(hardened));
        report.put("ignoredFromAnotherEdition", inventory.ignored(hardened));
        report.put(
                "dispositions",
                List.of(
                        "{\"roles\": [...]} assigns built-in roles: " + String.join(", ", ROLES),
                        "{\"disposition\": \"PUBLIC_ONLY\"} keeps the account with only the implicit PUBLIC role",
                        "{\"disposition\": \"SUSPENDED\"} keeps the account and its password but refuses authentication"));
        report.put(
                "recoveryPrerequisites",
                List.of(
                        "Name one recoveryAdministrator: an active identity with a native password, mapped to the admin"
                                + " role. Conversion is refused without one.",
                        "Required: an offline backup of the system database taken before the first start of this"
                                + " release, and another before applying the plan if the server started since. A"
                                + " release from before enforced roles would give every authenticated user"
                                + " unrestricted access again on the converted policy; never start one on it, restore"
                                + " that backup instead.",
                        "Keep authentication enabled. The conversion runs only at startup of the secured server and"
                                + " starts no recovery service.",
                        "Resolve every incompatible item before conversion."));
        var plan = new LinkedHashMap<String, Object>();
        plan.put("format", PLAN_FORMAT);
        plan.put("installation", installation);
        plan.put("inventory", inventory.fingerprint());
        plan.put("recoveryAdministrator", null);
        plan.put("identities", template);
        report.put("planTemplate", plan);
        try {
            var json = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report);
            Files.createDirectories(directory);
            var staged = Files.createTempFile(directory, REPORT_FILE, ".tmp");
            Files.writeString(staged, json + "\n", StandardCharsets.UTF_8);
            Files.move(staged, reportFile(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new IllegalStateException(
                    REQUIRED + " The preflight report could not be written to " + reportFile() + ": "
                            + failure.getMessage(),
                    failure);
        }
        if (inventory.converted())
            log.info(
                    "DozerDB security preflight: %d native identities, %d of them administrators kept by the"
                            + " upgrade and not yet reviewed. Report: %s",
                    inventory.identities().size(),
                    inventory.identities().stream().filter(Identity::unreviewed).count(),
                    reportFile());
        else
            log.warn(
                    "DozerDB security preflight: %d native identities with current FULL authority, %d incompatible"
                            + " items. Report: %s",
                    inventory.identities().size(), inventory.refusing(hardened).size(), reportFile());
    }

    static Plan validate(
            byte[] bytes, Inventory inventory, String installation, List<String> problems, boolean hardened) {
        Map<?, ?> plan;
        try {
            plan = JSON.readValue(bytes, Map.class);
        } catch (IOException failure) {
            plan = null;
        }
        if (plan == null) {
            problems.add("the plan is not a strict JSON object (duplicate keys, trailing data or size limits)");
            return null;
        }
        for (var key : plan.keySet())
            if (!PLAN_KEYS.contains(key))
                problems.add("unknown plan field '" + PolicyAuditEvent.safe(String.valueOf(key)) + "'");
        if (!PLAN_FORMAT.equals(plan.get("format"))) problems.add("format must be '" + PLAN_FORMAT + "'");
        if (!installation.equals(plan.get("installation")))
            problems.add("the plan was prepared for a different installation (expected " + installation + ")");
        if (!inventory.fingerprint().equals(plan.get("inventory")))
            problems.add("stale inventory: native identities changed since the preflight report; review the new"
                    + " report");
        for (var item : inventory.refusing(hardened)) problems.add("incompatible state: " + item);
        if (!(plan.get("identities") instanceof Map<?, ?> entries)) {
            problems.add("identities must map every identity name to a disposition");
            return null;
        }
        var byName = new LinkedHashMap<String, Identity>();
        for (var identity : inventory.identities()) byName.put(identity.name(), identity);
        for (var name : entries.keySet())
            if (!byName.containsKey(name))
                problems.add("unknown identity '" + PolicyAuditEvent.safe(String.valueOf(name)) + "'");
        var assignments = new ArrayList<Assignment>();
        for (var identity : byName.values()) {
            String label = "identity '" + PolicyAuditEvent.safe(identity.name()) + "'";
            var value = entries.get(identity.name());
            if (value == null) {
                problems.add(label + " has no disposition");
                continue;
            }
            var assignment = assignment(identity, value, label, problems);
            if (assignment != null) assignments.add(assignment);
        }
        var recovery = plan.get("recoveryAdministrator");
        var administrator = recovery instanceof String name ? byName.get(name) : null;
        if (administrator == null) problems.add("recoveryAdministrator must name an identity in the inventory");
        else {
            if (!administrator.eligibleRecoveryAdministrator())
                problems.add("recoveryAdministrator must be an active identity with a native password");
            boolean admin = assignments.stream()
                    .anyMatch(
                            a -> a.identity().equals(administrator) && a.roles().contains("admin"));
            if (!admin) problems.add("recoveryAdministrator must be mapped to the admin role");
        }
        return problems.isEmpty() ? new Plan(digest(bytes), administrator.name(), List.copyOf(assignments)) : null;
    }

    private static Assignment assignment(Identity identity, Object value, String label, List<String> problems) {
        if (!(value instanceof Map<?, ?> entry) || entry.size() != 1) {
            problems.add(label + " needs exactly one of 'roles' or 'disposition'");
            return null;
        }
        if (entry.get("roles") instanceof List<?> listed) {
            var roles = new LinkedHashSet<String>();
            for (var role : listed) {
                if (!(role instanceof String name) || !ROLES.contains(name)) {
                    problems.add(label + " names an unsupported role '" + PolicyAuditEvent.safe(String.valueOf(role))
                            + "'; use built-in roles " + String.join(", ", ROLES));
                    return null;
                }
                if (!roles.add(name)) {
                    problems.add(label + " repeats role '" + name + "'");
                    return null;
                }
            }
            if (roles.isEmpty()) {
                problems.add(label + " has an empty role list; use the PUBLIC_ONLY disposition instead");
                return null;
            }
            return new Assignment(identity, Disposition.ROLES, List.copyOf(roles));
        }
        var disposition = entry.get("disposition");
        if ("PUBLIC_ONLY".equals(disposition)) return new Assignment(identity, Disposition.PUBLIC_ONLY, List.of());
        if ("SUSPENDED".equals(disposition)) return new Assignment(identity, Disposition.SUSPENDED, List.of());
        problems.add(label + " has no reviewed disposition (" + PolicyAuditEvent.safe(String.valueOf(disposition))
                + "); use roles, PUBLIC_ONLY or SUSPENDED");
        return null;
    }

    /**
     * @param converted the policy state of an installation whose accounts an upgrade kept as administrators, or
     *     {@code null} for an installation without a role policy
     */
    private long apply(
            Transaction tx, NativePolicy policy, Node converted, Inventory inventory, Plan plan, String installation) {
        // One security log event per identity plus the completion event, on consecutive revisions.
        long revision = converted == null ? 0 : ((Number) converted.getProperty("revision")).longValue();
        long revisions = revision + plan.assignments().size() + 1L;
        var state = converted;
        if (state == null) state = NativePolicy.createState(tx, revisions);
        else {
            tx.acquireWriteLock(state);
            state.setProperty("revision", revisions);
            state.removeProperty(UNREVIEWED);
        }
        state.setProperty("migrationFormat", PLAN_FORMAT);
        state.setProperty("migrationPlan", plan.digest());
        state.setProperty("migrationInventory", inventory.fingerprint());
        state.setProperty("migrationInstallation", installation);
        if (converted == null) NativeRolePolicy.initializeBuiltins(tx);
        String recoveryId = null;
        for (var assignment : plan.assignments()) {
            var identity = assignment.identity();
            var user = user(tx, identity);
            // The plan states every membership: what an account held before the review is replaced.
            try (var memberships = user.getRelationships(Direction.OUTGOING, NativePolicy.MEMBER)) {
                for (var membership : memberships) membership.delete();
            }
            if (identity.name().equals(plan.recoveryAdministrator())) recoveryId = identity.id();
            var targets = new ArrayList<String>(List.of(identity.id()));
            String change = "userId=" + identity.id() + " name=" + PolicyAuditEvent.safe(identity.name())
                    + " disposition=" + assignment.disposition();
            if (assignment.disposition() == Disposition.ROLES) {
                for (var name : assignment.roles()) {
                    var role = NativeRolePolicy.require(tx, name);
                    user.createRelationshipTo(role, NativePolicy.MEMBER);
                    targets.add((String) role.getProperty("id"));
                }
                change += " roles=" + String.join(",", assignment.roles());
            }
            if (assignment.disposition() == Disposition.SUSPENDED)
                user.setProperty(KnownCommunitySecurityComponentVersion.USER_SUSPENDED, true);
            var event = policy.stage(tx, ++revision, "MIGRATE_USER", ACTOR, targets.toArray(String[]::new));
            event.put("reason", "EXPLICIT_MIGRATION");
            event.put(
                    "changes", new String[] {change, "plan=" + plan.digest(), "inventory=" + inventory.fingerprint()});
        }
        var event = policy.stage(tx, ++revision, "MIGRATE_POLICY", ACTOR, new String[] {recoveryId});
        event.put("reason", "EXPLICIT_MIGRATION");
        event.put("changes", new String[] {
            "format=" + PLAN_FORMAT,
            "plan=" + plan.digest(),
            "inventory=" + inventory.fingerprint(),
            "installation=" + installation,
            "identities=" + plan.assignments().size(),
            "recoveryAdministrator userId=" + recoveryId
        });
        if (revision != revisions) throw new IllegalStateException("Migration events do not match the plan");
        log.info(
                "DozerDB security migration staged: %d identities, plan %s, revision %d",
                plan.assignments().size(), plan.digest(), revision);
        return revision;
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException failure) {
            throw new IllegalStateException(REQUIRED + " The migration plan " + file + " cannot be read.", failure);
        }
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
