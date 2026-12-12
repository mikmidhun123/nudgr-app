import { AppState, NativeModules } from 'react-native';
import { scheduleAllows, canTriggerByRepeatPolicy, REPEAT_MODE } from './geoUtils';
import * as Location from 'expo-location';
import {
  registerGeofencesForNudges,
  stopSenderGeofences,
  evaluateSenderNudges,
  areGeofencesActive,
} from './backgroundGeofence';
import {
  subscribeSentNudges,
  NUDGE_STATUS,
  NUDGE_DISABLE_MODE,
  isNudgeActive,
  updateNudge,
} from '../db/nudges';

export * from './geoUtils';

/**
 * Starts the geofence monitor exclusively for Nudgrs SENT by this device's user (Phone A).
 * - Phone B (zero sent Nudgrs) never requests foreground/background location or starts watchers.
 * - Unmounting React cleans up JS listeners ONLY; OS geofences stay armed across Recents swipes
 *   and are only cleared on sign-out, account switch, or when zero active sender Nudgrs remain.
 */
export function startTriggerEngine({ uid, onStatus }) {
  let stopped = false;
  let fgWatcherSub = null;
  let sentNudges = [];
  let syncInProgress = false;
  let pendingSync = false;
  let pendingForceReRegister = false;
  let pendingRequestPerms = true;
  let lastEligibilityKey = '';
  const healedLegacyRepeatingIds = new Set();

  const isArmableCandidate = (nudge) => {
    if (!nudge || nudge.senderUid !== uid) return false;
    if (nudge.status === NUDGE_STATUS.CANCELLED) return false;
    if (nudge.enabled === false && nudge.disableMode === NUDGE_DISABLE_MODE.MANUAL) return false;
    const exp = nudge.schedule?.expiresAt;
    if (typeof exp === 'number' && exp > 0 && Date.now() >= exp) return false;
    const mode = nudge.repeatMode || REPEAT_MODE.ONCE;
    if (mode === REPEAT_MODE.ONCE) {
      return nudge.status === NUDGE_STATUS.ACTIVE || nudge.status === NUDGE_STATUS.SCHEDULED;
    }
    return true;
  };

  const eligibleNow = (nudge) =>
    isArmableCandidate(nudge) &&
    isNudgeActive(nudge) &&
    scheduleAllows(nudge) &&
    canTriggerByRepeatPolicy(nudge, new Date(), false);

  const eligibilityKey = () =>
    sentNudges
      .filter(eligibleNow)
      .map((nudge) => nudge.id)
      .sort()
      .join('|');

  const stopForegroundWatcher = () => {
    if (fgWatcherSub) {
      fgWatcherSub.remove();
      fgWatcherSub = null;
    }
  };

  const startForegroundWatcher = async (hasEligibleNow) => {
    stopForegroundWatcher();
    if (stopped || !hasEligibleNow) return;

    try {
      const fgPerm = await Location.getForegroundPermissionsAsync();
      if (stopped || fgPerm.status !== 'granted') return;

      const watcher = await Location.watchPositionAsync(
        {
          accuracy: Location.Accuracy.High,
          mayShowUserSettingsDialog: false,
          timeInterval: 8000,
          distanceInterval: 15,
        },
        async (loc) => {
          if (stopped || !loc?.coords) return;
          if (typeof NativeModules?.NudgrNativeModule?.evaluateSenderLocation === 'function') {
            await NativeModules.NudgrNativeModule.evaluateSenderLocation(
              loc.coords.latitude,
              loc.coords.longitude,
              typeof loc.coords.accuracy === 'number' ? loc.coords.accuracy : 50
            );
          } else {
            await evaluateSenderNudges(loc.coords, null, sentNudges);
          }
        }
      );
      if (stopped) {
        watcher.remove();
        return;
      }
      fgWatcherSub = watcher;
    } catch (_) {}
  };

  const syncGeofences = async ({ requestPermissions = true, forceReRegister = false } = {}) => {
    if (stopped) return;

    const allNudges = sentNudges.filter((n) => n?.id && n.senderUid === uid);
    lastEligibilityKey = eligibilityKey();

    // Auto-heal any repeating sender Nudgr left in legacy 'triggered'/'completed' status
    for (const n of allNudges) {
      const mode = n.repeatMode || REPEAT_MODE.ONCE;
      if (
        mode !== REPEAT_MODE.ONCE &&
        n.enabled !== false &&
        (n.status === NUDGE_STATUS.TRIGGERED || n.status === NUDGE_STATUS.COMPLETED) &&
        !healedLegacyRepeatingIds.has(n.id) &&
        typeof updateNudge === 'function'
      ) {
        healedLegacyRepeatingIds.add(n.id);
        updateNudge(n.id, { status: NUDGE_STATUS.ACTIVE }).catch(() => {
          healedLegacyRepeatingIds.delete(n.id);
        });
      }
    }

    // Include scheduled and today-paused sender Nudgrs so OS geofences remain armed across windows
    const armableNudges = allNudges.filter(
      (n) =>
        isArmableCandidate(n) &&
        typeof n.triggerLatitude === 'number' &&
        typeof n.triggerLongitude === 'number' &&
        typeof n.radiusKm === 'number'
    );

    // Phone B / zero armed sender Nudgrs: NEVER request location permissions
    if (armableNudges.length === 0) {
      if (onStatus) onStatus('no-active-nudges');
      stopForegroundWatcher();
      await stopSenderGeofences(uid, 'no_active_nudges');
      return;
    }

    const result = await registerGeofencesForNudges(
      armableNudges,
      () => !stopped,
      requestPermissions,
      forceReRegister
    );
    if (stopped) return;
    if (result.success > 0) {
      if (onStatus) onStatus('monitoring-geofence', result.success);
    } else if (onStatus) {
      onStatus('location-unavailable', result.reason);
    }

    const currentlyEligible = armableNudges.some((n) => isNudgeActive(n) && scheduleAllows(n));
    await startForegroundWatcher(currentlyEligible);

    if (currentlyEligible) {
      (async () => {
        try {
          const fgPerm = await Location.getForegroundPermissionsAsync();
          if (stopped || fgPerm.status !== 'granted') return;
          let initialLoc = null;
          try {
            initialLoc = await Location.getCurrentPositionAsync({
              accuracy: Location.Accuracy.Balanced,
              mayShowUserSettingsDialog: false,
            });
          } catch (_) {
            initialLoc = await Location.getLastKnownPositionAsync({ maxAge: 300000, requiredAccuracy: 500 });
          }
          if (!stopped && initialLoc?.coords) {
            await evaluateSenderNudges(initialLoc.coords, null, sentNudges);
          }
        } catch (_) {}
      })();
    }
  };

  const queueSync = async ({ requestPermissions = true, forceReRegister = false } = {}) => {
    if (stopped) return;
    if (syncInProgress) {
      pendingSync = true;
      pendingForceReRegister = pendingForceReRegister || forceReRegister;
      pendingRequestPerms = pendingRequestPerms || requestPermissions;
      return;
    }
    syncInProgress = true;
    try {
      await syncGeofences({ requestPermissions, forceReRegister });
    } finally {
      syncInProgress = false;
      if (pendingSync && !stopped) {
        const nextForce = pendingForceReRegister;
        const nextReqPerm = pendingRequestPerms;
        pendingSync = false;
        pendingForceReRegister = false;
        pendingRequestPerms = false;
        await queueSync({ requestPermissions: nextReqPerm, forceReRegister: nextForce });
      }
    }
  };

  const unsubSent = subscribeSentNudges(
    uid,
    async (nudges) => {
      if (stopped) return;
      sentNudges = nudges || [];
      await queueSync({ requestPermissions: true, forceReRegister: false });
    },
    (err) => console.warn('[triggerEngine] sent nudges subscription error:', err?.message)
  );

  // Re-assert OS geofences whenever user returns from Settings (e.g. after granting "Allow all the time")
  const appStateSub =
    typeof AppState?.addEventListener === 'function'
      ? AppState.addEventListener('change', (nextState) => {
          if (!stopped && nextState === 'active' && sentNudges.length > 0) {
            queueSync({ requestPermissions: false, forceReRegister: true }).catch(() => {});
          }
        })
      : null;

  const clock = setInterval(async () => {
    if (stopped) return;
    const hasArmable = sentNudges.some(isArmableCandidate);
    const activeInOs =
      hasArmable && typeof areGeofencesActive === 'function' ? await areGeofencesActive() : true;
    if (!stopped && (lastEligibilityKey !== eligibilityKey() || (hasArmable && !activeInOs))) {
      queueSync({ requestPermissions: false, forceReRegister: !activeInOs }).catch(() => {});
    }
  }, 30000);

  return function stopSessionListenersOnly() {
    clearInterval(clock);
    stopped = true;
    stopForegroundWatcher();
    if (appStateSub && typeof appStateSub.remove === 'function') appStateSub.remove();
    if (unsubSent) unsubSent();
  };
}
