import { NativeModules } from 'react-native';
import { queueTriggerIntent, isTransientTriggerError } from './triggerOutbox';
import * as TaskManager from 'expo-task-manager';
import * as Location from 'expo-location';
import AsyncStorage from '@react-native-async-storage/async-storage';
import { firebase } from '@react-native-firebase/app';
import firestore from '@react-native-firebase/firestore';
import '@react-native-firebase/auth';

import {
  NUDGE_STATUS,
  NUDGE_REPEAT_MODE,
  updateNudge,
  isNudgeActive,
} from '../db/nudges';
import {
  scheduleAllows,
  canTriggerByRepeatPolicy,
  hasExitedRadiusWithHysteresis,
  isWithinRadiusWithTolerance,
} from './geoUtils';
import { createTriggerEvent } from '../db/triggers';
import { showSenderNudgeTriggeredNotification } from '../notifications/localNotifications';
import { recordRuntimeStatus } from '../diagnostics/runtimeStatus';

function getAuth() {
  return firebase.auth();
}

function getFirestoreInstance() {
  return firebase.firestore();
}

function getServerTimestampFn() {
  return firestore.FieldValue.serverTimestamp();
}

function hasNativeSenderEngine() {
  return typeof NativeModules?.NudgrNativeModule?.syncSenderGeofences === 'function';
}

export const GEOFENCE_TASK = 'NUDGR_GEOFENCE_ENTER';
export const GEOFENCE_NUDGES_STORAGE_KEY = NativeModules?.NudgrNativeModule?.qaBuild
  ? '@nudgr_registered_geofence_nudges_qa'
  : '@nudgr_registered_geofence_nudges';
export const INSIDE_REGIONS_STORAGE_KEY = NativeModules?.NudgrNativeModule?.qaBuild
  ? '@nudgr_inside_regions_qa'
  : '@nudgr_inside_regions';
const LEGACY_MIGRATED_KEY = NativeModules?.NudgrNativeModule?.qaBuild
  ? '@nudgr_native_geofence_migrated_v1_qa'
  : '@nudgr_native_geofence_migrated_v1';

let geofenceOperations = Promise.resolve();
let registeredOwnerUid = null;
const serializeGeofences = (operation) => {
  const result = geofenceOperations.then(operation);
  geofenceOperations = result.catch(() => {});
  return result;
};

/**
 * One-time idempotent migration that unregisters any legacy expo-location geofences
 * and transfers @nudgr_inside_regions hysteresis state into native NudgrGeofenceStore.
 */
async function cleanupLegacyExpoGeofencingOnce(uid) {
  if (!hasNativeSenderEngine()) return;
  try {
    const done = await AsyncStorage.getItem(LEGACY_MIGRATED_KEY);
    if (done === '1') return;

    try {
      const rawInside = await AsyncStorage.getItem(INSIDE_REGIONS_STORAGE_KEY);
      if (rawInside && uid && typeof NativeModules?.NudgrNativeModule?.mergeLegacyInsideRegions === 'function') {
        const parsed = JSON.parse(rawInside);
        if (parsed?.uid === uid && parsed?.regions) {
          await NativeModules.NudgrNativeModule.mergeLegacyInsideRegions(uid, JSON.stringify(parsed.regions));
        }
      }
    } catch (_) {}

    await stopExpoGeofencesNow();
    try {
      if (typeof TaskManager.unregisterTaskAsync === 'function') {
        const isReg = await TaskManager.isTaskRegisteredAsync(GEOFENCE_TASK);
        if (isReg) await TaskManager.unregisterTaskAsync(GEOFENCE_TASK);
      }
    } catch (_) {}

    await AsyncStorage.removeItem(GEOFENCE_NUDGES_STORAGE_KEY);
    await AsyncStorage.removeItem(INSIDE_REGIONS_STORAGE_KEY);
    await AsyncStorage.setItem(LEGACY_MIGRATED_KEY, '1');
  } catch (_) {}
}

export async function getInsideRegions(uid) {
  if (!uid) return {};
  try {
    const raw = await AsyncStorage.getItem(INSIDE_REGIONS_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    if (parsed && parsed.uid === uid && parsed.regions && typeof parsed.regions === 'object') {
      return { ...parsed.regions };
    }
  } catch (_) {}
  return {};
}

export async function saveInsideRegions(uid, regions) {
  if (!uid) return;
  try {
    await AsyncStorage.setItem(INSIDE_REGIONS_STORAGE_KEY, JSON.stringify({ uid, regions: regions || {} }));
  } catch (_) {}
}

export async function setRegionInsideState(uid, nudgeId, inside) {
  if (!uid || !nudgeId) return;
  const current = await getInsideRegions(uid);
  if (inside) {
    current[nudgeId] = true;
  } else {
    delete current[nudgeId];
  }
  await saveInsideRegions(uid, current);
}

export async function removeDeletedNudgeFromGeofenceCache(nudgeId) {
  if (!nudgeId) return;
  if (typeof NativeModules?.NudgrNativeModule?.removeDeletedNudge === 'function') {
    try {
      await NativeModules.NudgrNativeModule.removeDeletedNudge(nudgeId);
    } catch (_) {}
  }
  try {
    const cachedRaw = await AsyncStorage.getItem(GEOFENCE_NUDGES_STORAGE_KEY);
    if (cachedRaw) {
      const list = JSON.parse(cachedRaw);
      if (Array.isArray(list)) {
        const filtered = list.filter((n) => n?.id !== nudgeId);
        await AsyncStorage.setItem(GEOFENCE_NUDGES_STORAGE_KEY, JSON.stringify(filtered));
      }
    }
  } catch (_) {}
  try {
    const rawInside = await AsyncStorage.getItem(INSIDE_REGIONS_STORAGE_KEY);
    if (rawInside) {
      const parsed = JSON.parse(rawInside);
      if (parsed?.regions && Object.prototype.hasOwnProperty.call(parsed.regions, nudgeId)) {
        delete parsed.regions[nudgeId];
        await AsyncStorage.setItem(INSIDE_REGIONS_STORAGE_KEY, JSON.stringify(parsed));
      }
    }
  } catch (_) {}
}

async function ensureFirebaseInitialized() {
  if (!firebase.apps.length) {
    try {
      firebase.initializeApp();
    } catch (e) {
      console.error('[GEOSVC][ERROR] Firebase init failed:', e.message);
      throw e;
    }
  }
}

async function resolveSenderUid() {
  try {
    await ensureFirebaseInitialized();
    const auth = getAuth();
    if (!auth.currentUser?.uid && typeof auth.authStateReady === 'function') {
      await auth.authStateReady();
    }
    const user = auth.currentUser;
    if (user?.uid) {
      return user.uid;
    }
  } catch (e) {
    console.warn('[GEOSVC] Auth resolution failed:', e.message);
  }
  return null;
}

/**
 * Evaluates the current device's SENT Nudgrs against GPS coords.
 * On Android builds, NudgrNativeModule.evaluateSenderLocation handles evaluation natively;
 * this function provides in-memory evaluation for non-Android / unit tests without 5s Firestore read amplification.
 */
export async function evaluateSenderNudges(coords, triggeredRegionId = null, providedNudges = null) {
  if (!coords || typeof coords.latitude !== 'number' || typeof coords.longitude !== 'number') {
    return;
  }

  if (typeof NativeModules?.NudgrNativeModule?.evaluateSenderLocation === 'function') {
    await NativeModules.NudgrNativeModule.evaluateSenderLocation(
      coords.latitude,
      coords.longitude,
      typeof coords.accuracy === 'number' ? coords.accuracy : 50
    );
    return;
  }

  const uid = await resolveSenderUid();
  if (!uid) {
    await recordRuntimeStatus('SENDER_AUTH_UNAVAILABLE', 'Skipped geofence evaluation: sender UID unavailable', {
      side: 'sender',
      outcome: 'SKIPPED',
      reasonCode: 'AUTH_NULL',
      regionId: triggeredRegionId || 'none',
    });
    return;
  }

  await recordRuntimeStatus('GEOFENCE_EVALUATE', 'Evaluating sender-owned Nudgrs', {
    side: 'sender',
    regionId: triggeredRegionId,
    senderUid: uid,
  });

  let allNudges = Array.isArray(providedNudges) ? providedNudges : [];

  if (allNudges.length === 0) {
    try {
      const cached = await AsyncStorage.getItem(GEOFENCE_NUDGES_STORAGE_KEY);
      if (cached) {
        const parsed = JSON.parse(cached);
        if (Array.isArray(parsed)) allNudges = parsed;
      }
    } catch (_) {}
  }

  // Only query Firestore on cold fallback when neither live subscription nor local cache has nudges
  if (allNudges.length === 0) {
    try {
      const db = getFirestoreInstance();
      const sentSnap = await db.collection('nudges').where('senderUid', '==', uid).get();
      allNudges = sentSnap.docs.map((doc) => ({ id: doc.id, ...doc.data() }));
    } catch (_) {}
  }

  const insideMap = await getInsideRegions(uid);
  let insideMapDirty = false;
  const now = new Date();

  const activeNudges = allNudges.filter((nudge) => {
    if (!nudge || nudge.senderUid !== uid) return false;
    const repeatMode = nudge.repeatMode || NUDGE_REPEAT_MODE.ONCE;
    if (repeatMode === NUDGE_REPEAT_MODE.ONCE) {
      return nudge.status === NUDGE_STATUS.ACTIVE || nudge.status === NUDGE_STATUS.SCHEDULED;
    }
    return nudge.status !== NUDGE_STATUS.CANCELLED;
  });

  for (const nudge of activeNudges) {
    if (insideMap[nudge.id] && hasExitedRadiusWithHysteresis(nudge, coords)) {
      delete insideMap[nudge.id];
      insideMapDirty = true;
    }

    if (!isNudgeActive(nudge, now)) continue;

    if (nudge.status === NUDGE_STATUS.SCHEDULED && scheduleAllows(nudge, now)) {
      try {
        await updateNudge(nudge.id, { status: NUDGE_STATUS.ACTIVE });
        nudge.status = NUDGE_STATUS.ACTIVE;
      } catch (_) {}
    }

    const repeatMode = nudge.repeatMode || NUDGE_REPEAT_MODE.ONCE;
    if (repeatMode === NUDGE_REPEAT_MODE.ONCE && nudge.status !== NUDGE_STATUS.ACTIVE && nudge.status !== NUDGE_STATUS.SCHEDULED) {
      continue;
    }

    if (!scheduleAllows(nudge, now)) continue;

    const isMatchingRegion = Boolean(
      triggeredRegionId && (triggeredRegionId === `nudgr-${nudge.id}` || triggeredRegionId === nudge.id)
    );
    const inside = isWithinRadiusWithTolerance(nudge, coords, isMatchingRegion);
    if (!inside) continue;

    const wasInside = Boolean(insideMap[nudge.id]);
    if (!canTriggerByRepeatPolicy(nudge, now, wasInside)) continue;

    await recordRuntimeStatus('TRIGGER_START', 'ENTER matched sender Nudgr', {
      side: 'sender',
      nudgeId: nudge.id,
      recipientUid: nudge.recipientUid,
    });
    try {
      const result = await createTriggerEvent(nudge.id, {
        senderUid: uid,
        recipientUid: nudge.recipientUid,
        triggerLatitude: coords.latitude,
        triggerLongitude: coords.longitude,
        triggeredAt: getServerTimestampFn(),
      });
      await recordRuntimeStatus('TRIGGER_WRITE', result.created ? 'Trigger event created' : 'Trigger event skipped', {
        side: 'sender',
        nudgeId: nudge.id,
        cooldown: !!result.cooldown,
        triggerEventId: result.id,
      });

      if (result.created || result.cooldown) {
        insideMap[nudge.id] = true;
        insideMapDirty = true;
      }

      if (result.created && typeof showSenderNudgeTriggeredNotification === 'function') {
        await showSenderNudgeTriggeredNotification({
          nudgeId: nudge.id,
          triggerEventId: result.id,
          recipientName: nudge.recipientName || 'your connection',
          triggerLabel: nudge.triggerLabel || '',
          title: nudge.title || '',
        });
      }
    } catch (err) {
      if (isTransientTriggerError(err)) {
        await queueTriggerIntent({
          uid,
          nudgeId: nudge.id,
          recipientUid: nudge.recipientUid,
          recipientName: nudge.recipientName || null,
          triggerLabel: nudge.triggerLabel || null,
          title: nudge.title || null,
          coords,
        });
      }
      await recordRuntimeStatus('TRIGGER_WRITE_FAILED', err.message, {
        side: 'sender',
        outcome: 'FAILED',
        nudgeId: nudge.id,
      });
    }
  }

  if (insideMapDirty) {
    await saveInsideRegions(uid, insideMap);
  }
}

// Retained only as non-Android fallback; on Android native NudgrGeofenceReceiver owns OS transitions.
if (!hasNativeSenderEngine() && typeof TaskManager?.defineTask === 'function') {
  TaskManager.defineTask(GEOFENCE_TASK, async ({ data, error }) => {
    if (error) return;
    const region = data?.region;
    const regions = data?.regions || (region ? [region] : []);
    const isEnter = data?.eventType === Location.GeofencingEventType.Enter;
    const isExit = data?.eventType === Location.GeofencingEventType.Exit;

    try {
      await ensureFirebaseInitialized();
    } catch (_) {}

    if (isExit) {
      const uid = await resolveSenderUid();
      if (uid) {
        for (const reg of regions.filter(Boolean)) {
          const rawId = reg.identifier?.startsWith('nudgr-') ? reg.identifier.slice(6) : reg.identifier;
          if (rawId) await setRegionInsideState(uid, rawId, false);
        }
      }
      return;
    }

    const enterRegions = isEnter ? regions.filter(Boolean) : [];
    for (const reg of enterRegions) {
      let coords = null;
      try {
        const loc = await Location.getCurrentPositionAsync({ accuracy: Location.Accuracy.Balanced, mayShowUserSettingsDialog: false });
        if (loc?.coords) coords = loc.coords;
      } catch (_) {
        try {
          const lastLoc = await Location.getLastKnownPositionAsync({ maxAge: 600000, requiredAccuracy: 1000 });
          if (lastLoc?.coords) coords = lastLoc.coords;
        } catch (__) {}
      }
      if (coords) {
        await evaluateSenderNudges(coords, reg.identifier);
      }
    }
  });
}

export async function ensureLocationPermissions(request = true) {
  try {
    const fg = await Location.getForegroundPermissionsAsync();
    if (fg.status !== 'granted') {
      if (!request) return false;
      const req = await Location.requestForegroundPermissionsAsync();
      if (req.status !== 'granted') return false;
    }
    const bg = await Location.getBackgroundPermissionsAsync();
    if (bg.status === 'granted') return true;
    if (!request) return false;
    const req = await Location.requestBackgroundPermissionsAsync();
    return req.status === 'granted';
  } catch (_) {
    return false;
  }
}

async function registerGeofencesNow(nudges, isCurrent, requestPermissions, forceReRegister = false) {
  if (!nudges || nudges.length === 0) {
    return { success: 0, failed: 0 };
  }

  const currentUid = await resolveSenderUid();
  if (!currentUid) {
    return { success: 0, failed: nudges.length, reason: 'sender-uid-unavailable' };
  }
  const senderNudges = nudges.filter((n) => n?.id && n.senderUid === currentUid);
  if (senderNudges.length === 0) {
    return { success: 0, failed: 0, reason: 'no-sender-nudges' };
  }

  if (!isCurrent()) return { success: 0, reason: 'session-ended' };
  const hasPerm = await ensureLocationPermissions(requestPermissions);
  if (!isCurrent() || getAuth().currentUser?.uid !== currentUid) return { success: 0, reason: 'session-ended' };

  if (hasNativeSenderEngine()) {
    await cleanupLegacyExpoGeofencingOnce(currentUid);
    // Sync snapshot even if permission is missing so native diagnostics & re-arm store know candidate count
    const rawRes = await NativeModules.NudgrNativeModule.syncSenderGeofences(
      currentUid,
      JSON.stringify(senderNudges),
      Boolean(forceReRegister)
    );
    const parsed = rawRes ? JSON.parse(rawRes) : { success: 0, failed: senderNudges.length };
    registeredOwnerUid = parsed.success > 0 ? currentUid : registeredOwnerUid;
    return parsed;
  }

  if (!hasPerm) {
    return { success: 0, failed: senderNudges.length, reason: 'permission-denied' };
  }

  try {
    await AsyncStorage.setItem(GEOFENCE_NUDGES_STORAGE_KEY, JSON.stringify(senderNudges));
  } catch (_) {}

  const regions = senderNudges
    .filter(
      (n) =>
        typeof n.triggerLatitude === 'number' &&
        typeof n.triggerLongitude === 'number' &&
        typeof n.radiusKm === 'number' &&
        n.id
    )
    .map((n) => ({
      identifier: `nudgr-${n.id}`,
      latitude: n.triggerLatitude,
      longitude: n.triggerLongitude,
      radius: n.radiusKm * 1000,
      notifyOnEnter: true,
      notifyOnExit: true,
    }));

  if (regions.length === 0) {
    return { success: 0, failed: senderNudges.length, reason: 'no-valid-regions' };
  }

  try {
    await stopExpoGeofencesNow();
    if (!isCurrent() || getAuth().currentUser?.uid !== currentUid) return { success: 0, reason: 'session-ended' };
    await Location.startGeofencingAsync(GEOFENCE_TASK, regions);
    registeredOwnerUid = currentUid;
    return { success: regions.length, failed: 0 };
  } catch (e) {
    return { success: 0, failed: regions.length, reason: e.message };
  }
}

async function stopExpoGeofencesNow() {
  try {
    const isRegistered = await TaskManager.isTaskRegisteredAsync(GEOFENCE_TASK);
    if (isRegistered) {
      const running = await Location.hasStartedGeofencingAsync(GEOFENCE_TASK);
      if (running) {
        await Location.stopGeofencingAsync(GEOFENCE_TASK);
      }
    }
  } catch (_) {}
}

async function clearPersistedSenderGeofencesNow() {
  try {
    await AsyncStorage.removeItem(GEOFENCE_NUDGES_STORAGE_KEY);
    await AsyncStorage.removeItem(INSIDE_REGIONS_STORAGE_KEY);
  } catch (_) {}
}

export async function areGeofencesActive() {
  if (typeof NativeModules?.NudgrNativeModule?.getGeofenceDiagnostics === 'function') {
    try {
      const diag = JSON.parse(await NativeModules.NudgrNativeModule.getGeofenceDiagnostics());
      return Boolean(diag?.geofencesStarted);
    } catch (_) {
      return false;
    }
  }
  try {
    const isRegistered = await TaskManager.isTaskRegisteredAsync(GEOFENCE_TASK);
    if (!isRegistered) return false;
    return await Location.hasStartedGeofencingAsync(GEOFENCE_TASK);
  } catch (_) {
    return false;
  }
}

export async function getRegisteredGeofences() {
  if (typeof NativeModules?.NudgrNativeModule?.getGeofenceDiagnostics === 'function') {
    try {
      const diag = JSON.parse(await NativeModules.NudgrNativeModule.getGeofenceDiagnostics());
      return {
        isRegistered: Boolean(diag?.taskRegistered),
        isStarted: Boolean(diag?.geofencesStarted),
        regions: new Array(diag?.activeRegionsCount || 0).fill(null),
        nativeDiagnostics: diag,
      };
    } catch (e) {
      return { isRegistered: false, isStarted: false, regions: [], error: e.message };
    }
  }
  try {
    const isRegistered = await TaskManager.isTaskRegisteredAsync(GEOFENCE_TASK);
    let isStarted = false;
    try {
      isStarted = await Location.hasStartedGeofencingAsync(GEOFENCE_TASK);
    } catch (_) {}

    let regions = [];
    try {
      const tasks = await TaskManager.getRegisteredTasksAsync();
      const geofenceTask = tasks.find((t) => t.taskName === GEOFENCE_TASK);
      regions = geofenceTask?.options?.regions || [];
    } catch (_) {}

    return { isRegistered, isStarted, regions };
  } catch (e) {
    return { isRegistered: false, isStarted: false, regions: [], error: e.message };
  }
}

export const registerGeofencesForNudges = (nudges, isCurrent = () => true, requestPermissions = true, forceReRegister = false) =>
  serializeGeofences(() =>
    isCurrent()
      ? registerGeofencesNow(nudges, isCurrent, requestPermissions, forceReRegister)
      : { success: 0, reason: 'session-ended' }
  );
export const stopGeofences = () =>
  serializeGeofences(async () => {
    if (typeof NativeModules?.NudgrNativeModule?.stopSenderGeofences === 'function') {
      await NativeModules.NudgrNativeModule.stopSenderGeofences(null, 'stop_all');
    }
    await stopExpoGeofencesNow();
  });
export const clearPersistedSenderGeofences = () => serializeGeofences(clearPersistedSenderGeofencesNow);
export const stopSenderGeofences = (uid, reason = 'sign_out') =>
  serializeGeofences(async () => {
    if (registeredOwnerUid && uid && registeredOwnerUid !== uid && getAuth().currentUser?.uid !== uid) return;
    if (typeof NativeModules?.NudgrNativeModule?.stopSenderGeofences === 'function') {
      await NativeModules.NudgrNativeModule.stopSenderGeofences(uid || null, reason);
    }
    await stopExpoGeofencesNow();
    await clearPersistedSenderGeofencesNow();
    registeredOwnerUid = null;
  });
