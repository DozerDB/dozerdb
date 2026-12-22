#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Generate the two approved, pinned Community lifecycle overlays into build output.

Neo4j Community source: community/kernel/src/main/java/org/neo4j/kernel/impl/api/
at d2f9c0e18a03a288258ace4297b4b983dddc24b2 (5.26.35), GPLv3.
This narrowly scoped source adaptation preserves the dependency's lifecycle behavior
except for explicit extension hooks and failed-admission cleanup. At this pin the kernel
builds its transactions in a private factory, resets them privately and hands workers the
pooled parent, so three seams the newer line inherits from upstream are opened here as well.
The source repository and dependency JARs remain untouched.
"""
import hashlib
import io
from pathlib import Path
import sys
import tarfile
import zipfile

PACKAGE = 'org/neo4j/kernel/impl/api/'
FAMILIES = ('KernelTransactionImplementation', 'KernelTransactions')
MANIFEST = 'META-INF/dozerdb/kernel-lifecycle.sha256'
# The two hosts and their nine companions at this pin, without the two anonymous enum bodies.
FAMILY_SIZE = 11
MODIFICATIONS = '''/*
 *  Modifications Copyright (c) DozerDB
 *  https://dozerdb.org
 */
// Source: Neo4j Community, community/kernel/src/main/java/org/neo4j/kernel/impl/api/;
// pinned 5.26.35 (d2f9c0e18a03a288258ace4297b4b983dddc24b2).
'''

FACTORY_SEAM = '''    /** DozerDB construction seam: the pool's transactions are built here, with the upstream arguments. */
    protected KernelTransactionImplementation lifecycleTransaction(
            org.neo4j.configuration.Config config,
            org.neo4j.kernel.internal.event.DatabaseTransactionEventListeners eventListeners,
            org.neo4j.kernel.impl.api.state.ConstraintIndexCreator constraintIndexCreator,
            TransactionCommitProcess commitProcess,
            org.neo4j.kernel.impl.api.chunk.TransactionRollbackProcess rollbackProcess,
            org.neo4j.kernel.impl.monitoring.TransactionMonitor transactionMonitor,
            org.neo4j.collection.pool.Pool<KernelTransactionImplementation> pool,
            org.neo4j.time.SystemNanoClock clock,
            java.util.concurrent.atomic.AtomicReference<org.neo4j.resources.CpuClock> cpuClock,
            org.neo4j.kernel.database.DatabaseTracers tracers,
            org.neo4j.storageengine.api.StorageEngine storageEngine,
            org.neo4j.kernel.impl.factory.AccessCapabilityFactory accessCapability,
            org.neo4j.io.pagecache.context.CursorContextFactory cursorContextFactory,
            org.neo4j.kernel.impl.util.collection.CollectionsFactorySupplier collectionsFactory,
            org.neo4j.kernel.impl.constraints.ConstraintSemantics constraintSemantics,
            org.neo4j.internal.schema.SchemaState schemaState,
            org.neo4j.token.TokenHolders tokenHolders,
            org.neo4j.values.ElementIdMapper elementIdMapper,
            org.neo4j.kernel.impl.api.index.IndexingService indexingService,
            org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore indexStatistics,
            org.neo4j.collection.Dependencies dependencies,
            org.neo4j.kernel.database.NamedDatabaseId databaseId,
            LeaseService leaseService,
            org.neo4j.memory.ScopedMemoryPool memoryPool,
            org.neo4j.dbms.database.readonly.DatabaseReadOnlyChecker readOnlyChecker,
            org.neo4j.kernel.impl.query.TransactionExecutionMonitor executionMonitor,
            org.neo4j.internal.kernel.api.security.AbstractSecurityLog securityLog,
            org.neo4j.kernel.impl.locking.LockManager lockManager,
            org.neo4j.kernel.impl.transaction.log.TransactionCommitmentFactory commitmentFactory,
            KernelTransactions transactions,
            org.neo4j.kernel.impl.api.txid.TransactionIdGenerator transactionIdGenerator,
            org.neo4j.dbms.DbmsRuntimeVersionProvider runtimeVersion,
            org.neo4j.kernel.KernelVersionProvider kernelVersion,
            org.neo4j.dbms.identity.ServerIdentity serverIdentity,
            org.neo4j.storageengine.api.enrichment.ApplyEnrichmentStrategy enrichmentStrategy,
            org.neo4j.storageengine.api.txstate.TransactionStateBehaviour transactionStateBehaviour,
            org.neo4j.monitoring.DatabaseHealth health,
            org.neo4j.logging.LogProvider logProvider,
            org.neo4j.storageengine.api.txstate.validation.TransactionValidatorFactory validatorFactory,
            org.neo4j.kernel.impl.api.transaction.serial.DatabaseSerialGuard serialGuard,
            boolean multiVersioned,
            org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.HostedOnMode mode) {
        return new KernelTransactionImplementation(
                config,
                eventListeners,
                constraintIndexCreator,
                commitProcess,
                rollbackProcess,
                transactionMonitor,
                pool,
                clock,
                cpuClock,
                tracers,
                storageEngine,
                accessCapability,
                cursorContextFactory,
                collectionsFactory,
                constraintSemantics,
                schemaState,
                tokenHolders,
                elementIdMapper,
                indexingService,
                indexStatistics,
                dependencies,
                databaseId,
                leaseService,
                memoryPool,
                readOnlyChecker,
                executionMonitor,
                securityLog,
                lockManager,
                commitmentFactory,
                transactions,
                transactionIdGenerator,
                runtimeVersion,
                kernelVersion,
                serverIdentity,
                enrichmentStrategy,
                transactionStateBehaviour,
                health,
                logProvider,
                validatorFactory,
                serialGuard,
                multiVersioned,
                mode);
    }

'''


def replace_once(source, old, new):
    if source.count(old) != 1:
        raise ValueError('Pinned lifecycle patch anchor is absent or ambiguous: ' + old[:80])
    return source.replace(old, new, 1)


def generate(archive, output, classes=None):
    with zipfile.ZipFile(archive) as sources:
        for name, expected in (
                ('KernelTransactionImplementation', '81c147a5dd7b6b097860304486d1cee5175e2c77974d6fde693dbe20e5b38a68'),
                ('KernelTransactions', 'fd7f63bcaf66f64a3e28136cf32395458e77d880af9d467938ebe6f08dd8244d')):
            raw = sources.read(PACKAGE + name + '.java')
            if hashlib.sha256(raw).hexdigest() != expected:
                raise ValueError('Unrecognized Neo4j source for lifecycle overlay: ' + name)
            source = raw.decode('utf-8')
            if name == 'KernelTransactionImplementation':
                # Constant-specific enum bodies create a recursive eager-linking cycle under Lookup.defineClass.
                # Preserve all six write-state transitions while removing the two anonymous subclasses.
                source = replace_once(source, '''    private enum TransactionWriteState {
        NONE,
        DATA {
            @Override
            TransactionWriteState upgradeToSchemaWrites() throws InvalidTransactionTypeKernelException {
                throw new InvalidTransactionTypeKernelException(
                        "Cannot perform schema updates in a transaction that has performed data updates.");
            }
        },
        SCHEMA {
            @Override
            TransactionWriteState upgradeToDataWrites() throws InvalidTransactionTypeKernelException {
                throw new InvalidTransactionTypeKernelException(
                        "Cannot perform data updates in a transaction that has performed schema updates.");
            }
        };

        TransactionWriteState upgradeToDataWrites() throws InvalidTransactionTypeKernelException {
            return DATA;
        }

        TransactionWriteState upgradeToSchemaWrites() throws InvalidTransactionTypeKernelException {
            return SCHEMA;
        }
    }''', '''    private enum TransactionWriteState {
        NONE, DATA, SCHEMA;

        TransactionWriteState upgradeToDataWrites() throws InvalidTransactionTypeKernelException {
            if (this == SCHEMA) throw new InvalidTransactionTypeKernelException(
                    "Cannot perform data updates in a transaction that has performed schema updates.");
            return DATA;
        }

        TransactionWriteState upgradeToSchemaWrites() throws InvalidTransactionTypeKernelException {
            if (this == DATA) throw new InvalidTransactionTypeKernelException(
                    "Cannot perform schema updates in a transaction that has performed data updates.");
            return SCHEMA;
        }
    }''')
                if classes is not None:
                    for anonymous in ('1', '2'):
                        (Path(classes) / PACKAGE / ('KernelTransactionImplementation$TransactionWriteState$'
                                                    + anonymous + '.class')).unlink(missing_ok=True)
                source = replace_once(source, '        this.commitProcess = commitProcess;', '''        this.commitProcess = (batch, writeEvent, applicationMode) -> {
            return commitProcess.commit(batch, beforeStorageCommit(writeEvent), applicationMode);
        };''')
                source = replace_once(source,
                    '            transactionEventListeners.beforeCommit(txState, true);',
                    '            transactionEventListeners.beforeCommit(txState, true);\n'
                    '            beforeIrreversibleCommit();')
                source = replace_once(source, '    private long commitTransaction() throws KernelException {', '''    /** DozerDB lifecycle seam: after callbacks, before PREPARE, including read-only commits. */
    protected void beforeIrreversibleCommit() {}

    /**
     * Default/chunked commit processes cross this point only after command validation. The commit process is
     * given the returned event, so a subclass can see the log append begin.
     */
    protected TransactionWriteEvent beforeStorageCommit(TransactionWriteEvent writeEvent) {
        return writeEvent;
    }

    /** Memory-only receipt, before after-commit callbacks and reset can obscure the outcome. */
    protected void irreversibleCommitCompleted(long result) {}

    /** Failed initialization never returns a partially initialized object to the pool. */
    final void abortFailedInitialization(Throwable failure) {
        closed = true;
        closing = false;
        failedCleanup = true;
        try {
            reset();
        } catch (Throwable cleanup) {
            failure.addSuppressed(cleanup);
        } finally {
            try {
                pool.dispose(this);
            } catch (Throwable cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
    }

    /** A worker's checks go through this parent; the default is the pooled transaction itself. */
    protected KernelTransaction workerParent() {
        return this;
    }

    private long commitTransaction() throws KernelException {''')
                # Upstream resets privately at this pin; the lease and its permits retire with the borrower.
                source = replace_once(source, '    private void reset() {', '    protected void reset() {')
                source = replace_once(source, '''                this,
                this.procedureView,
                heapEstimatorCacheConfig);''', '''                workerParent(),
                this.procedureView,
                heapEstimatorCacheConfig);''')
                source = replace_once(source, '            success = true;',
                    '            success = true;\n            irreversibleCommitCompleted(txId);')
            else:
                source = replace_once(source,
                    '        databaseSerialGuard.acquireSerialLock(tx);\n        return tx;', '''        try {
            databaseSerialGuard.acquireSerialLock(tx);
            transactionInitialized(tx);
            return tx;
        } catch (RuntimeException | Error failure) {
            try {
                tx.close();
            } catch (Throwable cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }''')
                source = replace_once(source,
                    '    private PrivilegeDatabaseReference getDatabaseReference(LoginContext loginContext) {', '''    /** DozerDB admission seam: initialization and serial acquisition have both completed. */
    protected void transactionInitialized(KernelTransaction transaction) {}

    private PrivilegeDatabaseReference getDatabaseReference(LoginContext loginContext) {''')
                source = replace_once(source, '                tx.initialize(\n', '                try {\n                    tx.initialize(\n')
                source = replace_once(source,
                    '                        procedureView);\n                return tx;', '''                        procedureView);
                } catch (RuntimeException | Error failure) {
                    tx.abortFailedInitialization(failure);
                    throw failure;
                }
                return tx;''')
                # Upstream constructs the transaction inside a private factory at this pin.
                source = replace_once(source,
                    '            KernelTransactionImplementation tx = new KernelTransactionImplementation(\n',
                    '            KernelTransactionImplementation tx = lifecycleTransaction(\n')
                source = replace_once(source,
                    '    private void assertCurrentThreadIsNotBlockingNewTransactions() {',
                    FACTORY_SEAM + '    private void assertCurrentThreadIsNotBlockingNewTransactions() {')
            # Keep the original copyright and license block exactly intact.
            header_end = source.index(' */\n') + len(' */\n')
            source = source[:header_end] + MODIFICATIONS + source[header_end:]
            target = Path(output) / PACKAGE / (name + '.java')
            target.parent.mkdir(parents=True, exist_ok=True)
            if not target.exists() or target.read_text() != source:
                target.write_text(source)


def family_class(name):
    return any(name == PACKAGE + base + '.class'
               or (name.startswith(PACKAGE + base + '$') and name.endswith('.class'))
               for base in FAMILIES)


def manifest(output):
    """Freeze every compiled top-level/companion class, after the real Java/Scala compile."""
    output = Path(output)
    classes = sorted(path for path in (output / PACKAGE).glob('*.class')
                     if family_class(path.relative_to(output).as_posix()))
    names = {path.relative_to(output).as_posix() for path in classes}
    if len(names) != FAMILY_SIZE or not {PACKAGE + base + '.class' for base in FAMILIES} <= names:
        raise ValueError('Pinned compiled lifecycle class family is incomplete or changed')
    target = output / MANIFEST
    target.parent.mkdir(parents=True, exist_ok=True)
    frozen = ''.join(hashlib.sha256(path.read_bytes()).hexdigest() + '  '
                     + path.relative_to(output).as_posix() + '\n' for path in classes)
    if not target.exists() or target.read_text() != frozen:
        target.write_text(frozen)


def parity(root):
    """Compare the tested compiled families with every packaged delivery form, including all companions."""
    root = Path(root)
    output = root / 'core/target/classes'
    frozen = (output / MANIFEST).read_bytes()
    expected = dict(line.split('  ', 1)[::-1] for line in frozen.decode().splitlines())

    def check(jar, label):
        names = [name for name in jar.namelist() if family_class(name)]
        if len(names) != len(set(names)) or set(names) != set(expected):
            raise ValueError('Packaged lifecycle class family differs: ' + label)
        if jar.read(MANIFEST) != frozen:
            raise ValueError('Packaged lifecycle manifest differs: ' + label)
        for name, digest in expected.items():
            if hashlib.sha256(jar.read(name)).hexdigest() != digest:
                raise ValueError('Packaged lifecycle bytes differ: ' + label + ':' + name)
        print('PASS lifecycle parity: ' + label + ' (' + str(len(names)) + ' classes)')

    for name, digest in expected.items():
        if hashlib.sha256((output / name).read_bytes()).hexdigest() != digest:
            raise ValueError('Tested lifecycle output no longer matches its manifest: ' + name)
    import json
    version = json.loads((root / 'distribution/config.json').read_text())['distributionVersion']
    core = 'dozerdb-core-' + version + '.jar'
    plugin = 'dozerdb-plugin-' + version + '.jar'
    for artifact in (root / 'core/target' / core, root / 'plugin/target' / plugin,
                     root / 'distribution/target' / plugin):
        with zipfile.ZipFile(artifact) as jar:
            check(jar, str(artifact))
    for suffix in ('unix.tar.gz', 'windows.zip'):
        archive = root / 'distribution/target' / ('dozerdb-' + version + '-' + suffix)
        entry = 'dozerdb-' + version + '/lib/' + core
        if suffix.endswith('.zip'):
            with zipfile.ZipFile(archive) as packed:
                data = packed.read(entry)
        else:
            with tarfile.open(archive, 'r:gz') as packed:
                data = packed.extractfile(entry).read()
        with zipfile.ZipFile(io.BytesIO(data)) as jar:
            check(jar, str(archive))


if __name__ == '__main__':
    if sys.argv[1] == '--manifest':
        manifest(sys.argv[2])
    elif sys.argv[1] == '--parity':
        parity(sys.argv[2])
    else:
        generate(sys.argv[1], sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else None)
