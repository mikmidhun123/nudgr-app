const functions = require('firebase-functions/v1');
const { initializeApp } = require('firebase-admin/app');
const { getFirestore, FieldValue } = require('firebase-admin/firestore');
const { getMessaging } = require('firebase-admin/messaging');
initializeApp();

const { createDelivery } = require('./delivery');
const delivery = createDelivery({ getFirestore, getMessaging, FieldValue, logger: functions.logger });
const runtime = typeof functions.runWith === 'function'
  ? functions.runWith({ maxInstances: 10, timeoutSeconds: 60 })
  : functions;

// Atomic parent nudge status updates are committed directly inside the sender's trigger transaction
// (NudgrGeofenceWorker.kt / triggers.js) and enforced by firestore.rules, so updateNudgeOnTrigger is retired.
exports.sendNudgeOnTrigger = runtime.firestore
  .document('nudges/{nudgeId}/triggerEvents/{triggerEventId}')
  .onCreate(delivery.deliver);

exports.retryPendingNudges = runtime.pubsub.schedule('every 1 minutes').onRun(delivery.retryDue);
exports.expireStaleDevices = runtime.pubsub.schedule('every 24 hours').onRun(delivery.expireStaleDevices);

exports.getVoiceUploadUrl = runtime.https.onRequest((req, res) => {
  const { handleGetVoiceUploadUrl } = require('./r2');
  return handleGetVoiceUploadUrl(req, res);
});

exports.getVoiceDownloadUrl = runtime.https.onRequest((req, res) => {
  const { handleGetVoiceDownloadUrl } = require('./r2');
  return handleGetVoiceDownloadUrl(req, res);
});

exports.connectByCode = runtime.https.onRequest((req, res) => require('./connections').handleConnectByCode(req, res));

exports.deleteNudge = runtime.https.onRequest((req, res) => require('./nudges').handleDeleteNudge(req, res));

// Older clients keep private account records during rollout. Publish display fields only.
exports.syncPublicProfile = runtime.firestore.document('users/{uid}').onWrite(async (change, context) => {
  if (!change.after.exists) return getFirestore().collection('profiles').doc(context.params.uid).delete();
  return getFirestore().collection('profiles').doc(context.params.uid)
    .set(require('./connections').profile(context.params.uid, change.after.data()));
});
