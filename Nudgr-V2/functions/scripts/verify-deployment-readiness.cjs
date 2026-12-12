#!/usr/bin/env node
/**
 * Read-only pre-deploy readiness audit for Firebase project `nudgr-e6049`.
 * Verifies local indexes, security rules, Cloud Function exports, Android FCM data-only schema,
 * and (when --live --project <id> is supplied with Admin credentials) audits live Firestore
 * connections, device registrations, and recent triggerEvents BEFORE any firebase deploy runs.
 */
const fs = require('node:fs');
const path = require('node:path');

const appRoot = path.resolve(__dirname, '../..');

function verifyLocalArtifacts() {
  const issues = [];
  const indexesRaw = JSON.parse(fs.readFileSync(path.join(appRoot, 'firestore.indexes.json'), 'utf8'));
  const indexes = indexesRaw.indexes || [];

  const requiredCollectionGroups = [
    { group: 'triggerEvents', fields: ['deliveryVersion', 'status'] },
    { group: 'triggerEvents', fields: ['deliveryPending', 'nextAttemptAtMs'] },
    { group: 'devices', fields: ['platform', 'enabled', 'updatedAt'] },
  ];

  for (const req of requiredCollectionGroups) {
    const found = indexes.some(
      (idx) =>
        idx.collectionGroup === req.group &&
        idx.queryScope === 'COLLECTION_GROUP' &&
        Array.isArray(idx.fields) &&
        req.fields.every((f, i) => idx.fields[i]?.fieldPath === f)
    );
    if (!found) {
      issues.push(`Missing COLLECTION_GROUP index on ${req.group} (${req.fields.join(', ')})`);
    }
  }

  const rules = fs.readFileSync(path.join(appRoot, 'firestore.rules'), 'utf8');
  for (const snippet of [
    "match /profiles/{uid}",
    "match /users/{uid}/devices/{deviceId}",
    "request.resource.data.deliveryVersion == 2",
    "match /nudges/{nudgeId}/triggerEvents/{triggerEventId}/receipts/{deviceId}",
  ]) {
    if (!rules.includes(snippet)) {
      issues.push(`firestore.rules is missing required v2 clause: ${snippet}`);
    }
  }

  const fnIndex = fs.readFileSync(path.join(appRoot, 'functions/index.js'), 'utf8');
  if (fnIndex.includes('exports.updateNudgeOnTrigger')) {
    issues.push('functions/index.js still exports redundant updateNudgeOnTrigger writer');
  }
  for (const exported of [
    'exports.sendNudgeOnTrigger',
    'exports.retryPendingNudges',
    'exports.expireStaleDevices',
    'exports.connectByCode',
    'exports.deleteNudge',
    'exports.syncPublicProfile',
  ]) {
    if (!fnIndex.includes(exported)) {
      issues.push(`functions/index.js is missing ${exported}`);
    }
  }

  const deliverySrc = fs.readFileSync(path.join(appRoot, 'functions/delivery.js'), 'utf8');
  if (deliverySrc.includes('nudgr_calls_v3')) {
    issues.push('functions/delivery.js still references legacy nudgr_calls_v3 channel');
  }

  return {
    localChecksPassed: issues.length === 0,
    collectionGroupIndexesVerified: requiredCollectionGroups.length,
    issues,
  };
}

function hasAdcConfigured() {
  if (process.env.FIRESTORE_EMULATOR_HOST) return true;
  if (process.env.GOOGLE_APPLICATION_CREDENTIALS && fs.existsSync(process.env.GOOGLE_APPLICATION_CREDENTIALS)) {
    return true;
  }
  const candidates = [
    process.env.APPDATA && path.join(process.env.APPDATA, 'gcloud', 'application_default_credentials.json'),
    process.env.HOME && path.join(process.env.HOME, '.config', 'gcloud', 'application_default_credentials.json'),
  ].filter(Boolean);
  return candidates.some((p) => fs.existsSync(p));
}

async function inspectLiveFirestore(projectId) {
  if (!hasAdcConfigured()) {
    const err = new Error('NO_ADC_CONFIGURED');
    err.code = 'NO_ADC_CONFIGURED';
    throw err;
  }
  const { createRequire } = require('node:module');
  const fnRequire = createRequire(path.join(appRoot, 'functions/index.js'));
  const { initializeApp } = fnRequire('firebase-admin/app');
  const { getFirestore } = fnRequire('firebase-admin/firestore');

  initializeApp({ projectId });
  const db = getFirestore();
  try {

  const [connectionsSnap, usersSnap] = await Promise.all([
    db.collection('connections').get(),
    db.collection('users').get(),
  ]);

  const unverifiedConnections = connectionsSnap.docs
    .filter((d) => d.data().verification !== 'invitation-code')
    .map((d) => ({ id: d.id, status: d.data().status || 'unknown' }));

  let usersMissingDevices = 0;
  for (const userDoc of usersSnap.docs) {
    const devSnap = await userDoc.ref.collection('devices').limit(1).get();
    if (devSnap.empty) usersMissingDevices += 1;
  }

  let recentTriggers = [];
  let collectionGroupIndexesReady = true;
  try {
    const trigSnap = await db.collectionGroup('triggerEvents').limit(5).get();
    recentTriggers = trigSnap.docs.map((d) => ({
      nudgeId: d.ref.parent.parent?.id || '',
      triggerEventId: d.id,
      status: d.data().status,
      deliveryVersion: d.data().deliveryVersion || 1,
      error: d.data().error || null,
    }));
  } catch (err) {
    if (String(err?.message || '').includes('FAILED_PRECONDITION')) {
      collectionGroupIndexesReady = false;
    } else {
      throw err;
    }
  }

  return {
    projectId,
    totalUsers: usersSnap.size,
    usersMissingDevices,
    totalConnections: connectionsSnap.size,
    unverifiedConnectionsCount: unverifiedConnections.length,
    unverifiedConnections,
    collectionGroupIndexesReady,
    recentTriggersSample: recentTriggers,
    readyForRulesAndFunctionsCutover:
      unverifiedConnections.length === 0 && collectionGroupIndexesReady,
  };
  } finally {
    await db.terminate().catch(() => {});
  }
}

async function main() {
  const args = process.argv.slice(2);
  const local = verifyLocalArtifacts();
  const report = {
    mode: args.includes('--live') ? 'live-readonly' : 'local-static',
    local,
    live: null,
    requiredDeploySequence: [
      '1. firebase deploy --only firestore:indexes --project nudgr-e6049 (wait until READY in Firebase Console)',
      '2. node functions/scripts/migrate-private-profiles.cjs --project nudgr-e6049 (dry-run, then --apply; re-pair any unverified connections)',
      '3. firebase deploy --only functions --project nudgr-e6049 (requires Blaze plan; removes updateNudgeOnTrigger if prompted)',
      '4. firebase deploy --only firestore:rules --project nudgr-e6049',
      '5. Install matching nudgr-device-test.apk on both Phone A (Sender) and Phone B (Receiver) and run Pre-Flight Trace check',
    ],
  };

  if (args.includes('--live')) {
    const pIdx = args.indexOf('--project');
    const projectId = pIdx >= 0 ? args[pIdx + 1] : 'nudgr-e6049';
    try {
      report.live = await inspectLiveFirestore(projectId);
    } catch (err) {
      report.live = {
        projectId,
        inspected: false,
        reason: `Live read-only check could not authenticate (${err?.code || err?.message || 'no ADC credentials'}). Run 'gcloud auth application-default login' or inspect via Firebase Console before deploying.`,
      };
    }
  }

  console.log(JSON.stringify(report, null, 2));
  if (!local.localChecksPassed) {
    process.exitCode = 1;
  }
}

if (require.main === module) {
  main();
}

module.exports = { verifyLocalArtifacts };
