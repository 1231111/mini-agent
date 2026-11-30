const JAVA_MIGRATION = /^BOOT-INF\/classes\/com\/miniagent\/migration\/V([0-9]+(?:[._][0-9]+)*)__[^/$]+\.class$/;
const SQL_MIGRATION = /^BOOT-INF\/classes\/db\/migration\/V([0-9]+(?:[._][0-9]+)*)__[^/]+\.sql$/;

export function normalizeFlywayVersion(value) {
    if (typeof value !== 'string' || !/^[0-9]+(?:[._][0-9]+)*$/.test(value)) return null;
    const parts = value.replaceAll('_', '.').split('.').map(part => BigInt(part).toString());
    while (parts.length > 1 && parts.at(-1) === '0') parts.pop();
    return parts.join('.');
}

function compareVersions(left, right) {
    if (!/^[0-9]+(?:\.[0-9]+)*$/.test(left) || !/^[0-9]+(?:\.[0-9]+)*$/.test(right))
        return left.localeCompare(right);
    const a = left.split('.').map(BigInt), b = right.split('.').map(BigInt);
    for (let index = 0; index < Math.max(a.length, b.length); index++) {
        const av = a[index] ?? 0n, bv = b[index] ?? 0n;
        if (av < bv) return -1;
        if (av > bv) return 1;
    }
    return 0;
}

export function discoverJarMigrationVersions(entries) {
    const byVersion = new Map();
    for (const entry of entries) {
        if (entry.includes('$')) continue; // Ignore compiled nested classes of a single Java migration.
        const match = JAVA_MIGRATION.exec(entry) ?? SQL_MIGRATION.exec(entry);
        if (!match) continue;
        const version = normalizeFlywayVersion(match[1]);
        if (!version) continue;
        const sources = byVersion.get(version) ?? [];
        sources.push(entry);
        byVersion.set(version, sources);
    }
    const duplicates = [...byVersion.entries()]
        .filter(([, sources]) => sources.length > 1)
        .map(([version, sources]) => ({ version, sources }));
    const versions = [...byVersion.keys()].sort(compareVersions);
    return { versions, duplicates };
}

export function parseDesktopBaselineVersion(source) {
    if (typeof source !== 'string') return null;
    const matches = [...source.matchAll(/^\s*baseline-version:\s*["']?([0-9]+(?:[._][0-9]+)*)["']?\s*(?:#.*)?$/gm)];
    if (matches.length !== 1) return null;
    return normalizeFlywayVersion(matches[0][1]);
}

export function parseFlywayHistoryOutput(output) {
    const rows = [];
    const pattern = /SMOKE_FLYWAY_ROW\|([^|\r\n]*)\|([^|\r\n]*)\|([01])/g;
    for (const match of output.matchAll(pattern)) {
        const rawVersion = match[1].trim();
        const type = match[2].trim().toUpperCase();
        // Flyway stores the schema-history metadata table as a successful TABLE
        // row with no version. It is not an applied migration and must not join
        // the artifact version comparison.
        if (!rawVersion && type === 'TABLE') continue;
        const version = normalizeFlywayVersion(rawVersion) ?? `UNVERSIONED:${type || 'UNKNOWN'}`;
        rows.push({
            version,
            type,
            success: match[3] === '1'
        });
    }
    return rows;
}

export function compareFlywayMigrationSets(migrationVersions, baselineVersion, historyRows, jarDuplicates = []) {
    const baseline = normalizeFlywayVersion(baselineVersion);
    if (!baseline) throw new Error('SMOKE_FLYWAY_BASELINE_UNAVAILABLE');
    const normalizedMigrations = migrationVersions.map(normalizeFlywayVersion);
    if (normalizedMigrations.some(version => !version)) throw new Error('SMOKE_JAR_MIGRATION_VERSION_INVALID');

    const expected = [...new Set([baseline, ...normalizedMigrations.filter(version => compareVersions(version, baseline) > 0)])]
        .sort(compareVersions);
    const successful = historyRows.filter(row => row.success).map(row => row.version).sort(compareVersions);
    const failed = historyRows.filter(row => !row.success).map(row => row.version).sort(compareVersions);
    const counts = new Map();
    for (const version of successful) counts.set(version, (counts.get(version) ?? 0) + 1);
    const successfulSet = new Set(successful);
    const expectedSet = new Set(expected);
    const missing = expected.filter(version => !successfulSet.has(version));
    const unexpected = successful.filter(version => !expectedSet.has(version));
    const duplicateHistoryVersions = [...counts.entries()]
        .filter(([, count]) => count > 1)
        .map(([version]) => version)
        .sort(compareVersions);

    return {
        expectedVersions: expected,
        successfulVersions: [...successfulSet].sort(compareVersions),
        failedVersions: failed,
        missingVersions: missing,
        unexpectedVersions: [...new Set(unexpected)].sort(compareVersions),
        duplicateJarVersions: jarDuplicates,
        duplicateHistoryVersions,
        passed: failed.length === 0 && missing.length === 0 && unexpected.length === 0
            && jarDuplicates.length === 0 && duplicateHistoryVersions.length === 0
    };
}
