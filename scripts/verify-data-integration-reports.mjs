#!/usr/bin/env node
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { discoverDataTests, prepareDataManifest, readDataManifest, validateDataReports } from './run-data-integration.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
try {
    let evidenceDir, manifestPath, prepare = false;
    for (let index = 2; index < process.argv.length; index++) {
        const argument = process.argv[index];
        if (argument === '--prepare' && !prepare) prepare = true;
        else if (argument === '--manifest' && !manifestPath && process.argv[index + 1]) manifestPath = path.resolve(process.argv[++index]);
        else if (argument.startsWith('--manifest=') && !manifestPath && argument.slice(11)) manifestPath = path.resolve(argument.slice(11));
        else if (argument === '--evidence-dir' && !evidenceDir && process.argv[index + 1]) evidenceDir = path.resolve(process.argv[++index]);
        else if (argument.startsWith('--evidence-dir=') && !evidenceDir && argument.slice(15)) evidenceDir = path.resolve(argument.slice(15));
        else throw new Error('INVALID_DATA_REPORT_VERIFIER_ARGUMENT');
    }
    if (!manifestPath && evidenceDir) manifestPath = path.join(evidenceDir, 'manifest.json');
    if (!manifestPath || prepare && evidenceDir) throw new Error('DATA_RUN_MANIFEST_REQUIRED');
    if (prepare) console.log(prepareDataManifest(repository, manifestPath).runId);
    else {
        const manifest = readDataManifest(repository, manifestPath);
        const summary = validateDataReports(discoverDataTests(repository), evidenceDir || repository,
            { layout: evidenceDir ? 'isolated' : 'module-target', manifest, requireCompleted: true });
        console.log(JSON.stringify({ status: 'PASS', releaseEligible: false, runId: manifest.runId, ...summary }));
    }
} catch (error) {
    console.error(error.message);
    process.exitCode = 1;
}
