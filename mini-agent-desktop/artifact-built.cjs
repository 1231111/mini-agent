const { recordCompletedArtifact } = require('./src/package-proof.cjs');

// Called and awaited by electron-builder for completed distributable artifacts.
exports.default = async function artifactBuildCompleted(event) {
  recordCompletedArtifact(event);
};
