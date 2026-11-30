import test from 'node:test';
import assert from 'node:assert/strict';
import { compareFlywayMigrationSets, discoverJarMigrationVersions,
    normalizeFlywayVersion, parseDesktopBaselineVersion, parseFlywayHistoryOutput }
    from './flyway-migration-set.mjs';

test('discovers packaged Java and SQL migrations and ignores nested Java classes', () => {
    const discovered = discoverJarMigrationVersions([
        'BOOT-INF/classes/com/miniagent/migration/V9__first.class',
        'BOOT-INF/classes/com/miniagent/migration/V9__first$Nested.class',
        'BOOT-INF/classes/com/miniagent/migration/V51__events.class',
        'BOOT-INF/classes/db/migration/V1__baseline.sql',
        'BOOT-INF/classes/db/migration/V51__duplicate.sql',
        'BOOT-INF/classes/com/miniagent/other/V52__not-a-migration.class'
    ]);
    assert.deepEqual(discovered.versions, ['1', '9', '51']);
    assert.deepEqual(discovered.duplicates, [{ version: '51', sources: [
        'BOOT-INF/classes/com/miniagent/migration/V51__events.class',
        'BOOT-INF/classes/db/migration/V51__duplicate.sql'
    ] }]);
});

test('normalizes Flyway version segments without numeric overflow', () => {
    assert.equal(normalizeFlywayVersion('0008'), '8');
    assert.equal(normalizeFlywayVersion('9_0_0'), '9');
    assert.equal(normalizeFlywayVersion('9.10'), '9.10');
    assert.equal(normalizeFlywayVersion('not-a-version'), null);
});

test('reads exactly one desktop baseline from packaged configuration', () => {
    assert.equal(parseDesktopBaselineVersion('flyway:\n  baseline-version: 8\n'), '8');
    assert.equal(parseDesktopBaselineVersion('flyway:\n  baseline-version: 8\n  baseline-version: 9\n'), null);
    assert.equal(parseDesktopBaselineVersion('flyway:\n  baseline-version: latest\n'), null);
});

test('an added jar migration is reported missing until Flyway records it successfully', () => {
    const rows = parseFlywayHistoryOutput([
        'SMOKE_FLYWAY_ROW|8|BASELINE|1',
        'SMOKE_FLYWAY_ROW|9|JDBC|1',
        'SMOKE_FLYWAY_ROW|50|JDBC|1'
    ].join('\n'));
    const result = compareFlywayMigrationSets(['9', '50', '51'], '8', rows);
    assert.deepEqual(result.missingVersions, ['51']);
    assert.equal(result.passed, false);
});

test('a removed jar migration is reported unexpected in Flyway history', () => {
    const rows = parseFlywayHistoryOutput([
        'SMOKE_FLYWAY_ROW|8|BASELINE|1',
        'SMOKE_FLYWAY_ROW|9|JDBC|1',
        'SMOKE_FLYWAY_ROW|50|JDBC|1'
    ].join('\n'));
    const result = compareFlywayMigrationSets(['9'], '8', rows);
    assert.deepEqual(result.unexpectedVersions, ['50']);
    assert.equal(result.passed, false);
});

test('reports failed and duplicate recorded migrations as a mismatch', () => {
    const rows = parseFlywayHistoryOutput([
        'SMOKE_FLYWAY_ROW|8|BASELINE|1',
        'SMOKE_FLYWAY_ROW|9|JDBC|1',
        'SMOKE_FLYWAY_ROW|10|JDBC|0',
        'SMOKE_FLYWAY_ROW|9.0|JDBC|1'
    ].join('\n'));
    const result = compareFlywayMigrationSets(['9', '10'], '8', rows);
    assert.deepEqual(result.failedVersions, ['10']);
    assert.deepEqual(result.duplicateHistoryVersions, ['9']);
    assert.equal(result.passed, false);
});

test('an unversioned history entry is unexpected instead of crashing the comparison', () => {
    const rows = parseFlywayHistoryOutput([
        'SMOKE_FLYWAY_ROW|8|BASELINE|1',
        'SMOKE_FLYWAY_ROW|9|JDBC|1',
        'SMOKE_FLYWAY_ROW||SQL|1'
    ].join('\n'));
    const result = compareFlywayMigrationSets(['9'], '8', rows);
    assert.deepEqual(result.unexpectedVersions, ['UNVERSIONED:SQL']);
    assert.equal(result.passed, false);
});

test('ignores the Flyway schema-history TABLE metadata row but rejects unversioned migrations', () => {
    const rows = parseFlywayHistoryOutput([
        'SMOKE_FLYWAY_ROW||TABLE|1',
        'SMOKE_FLYWAY_ROW|8|BASELINE|1',
        'SMOKE_FLYWAY_ROW|9|JDBC|1'
    ].join('\n'));
    assert.deepEqual(rows.map(row => row.version), ['8', '9']);
    assert.equal(compareFlywayMigrationSets(['9'], '8', rows).passed, true);
});

test('reports all failed migration versions absent from history and includes the baseline', () => {
    const rows = parseFlywayHistoryOutput('SMOKE_FLYWAY_ROW|8|BASELINE|1\nSMOKE_FLYWAY_ROW|9|JDBC|1');
    const result = compareFlywayMigrationSets(['1', '9'], '8', rows);
    assert.deepEqual(result.expectedVersions, ['8', '9']);
    assert.deepEqual(result.missingVersions, []);
    assert.equal(result.passed, true);
});
