import * as Location from 'expo-location';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {
  GEOFENCE_NUDGES_STORAGE_KEY,
  getRegisteredGeofences,
  registerGeofencesForNudges,
} from './backgroundGeofence';
import { getNativeSystemReadiness } from '../notifications/nativeNotificationBridge';

export async function getGeofenceDiagnostics() {
  const [verified, readiness] = await Promise.all([
    getRegisteredGeofences(),
    getNativeSystemReadiness(),
  ]);

  if (verified?.nativeDiagnostics) {
    const nd = verified.nativeDiagnostics;
    return {
      engine: nd.engine || 'native_kotlin_geofencing_client',
      taskRegistered: Boolean(nd.taskRegistered),
      geofencesStarted: Boolean(nd.geofencesStarted),
      activeRegionsCount: Number(nd.activeRegionsCount || 0),
      armedNudgesCount: Number(nd.armedNudgesCount || 0),
      totalSenderNudges: Number(nd.totalSenderNudges || 0),
      pendingOutboxCount: Number(nd.pendingOutboxCount || 0),
      foregroundPermission: nd.foregroundPermission || 'unknown',
      backgroundPermission: nd.backgroundPermission || 'unknown',
      locationServicesEnabled: Boolean(nd.locationServicesEnabled),
      wasForceStoppedPreviously: Boolean(nd.wasForceStoppedPreviously),
      lastError: nd.lastError || '',
      statusMessage: nd.statusMessage || 'Unknown status',
      systemReadiness: readiness,
    };
  }

  let servicesEnabled = false;
  let fgStatus = 'unknown';
  let bgStatus = 'unknown';
  try {
    const [fgPerm, bgPerm, services] = await Promise.all([
      Location.getForegroundPermissionsAsync(),
      Location.getBackgroundPermissionsAsync(),
      Location.hasServicesEnabledAsync(),
    ]);
    fgStatus = fgPerm.status;
    bgStatus = bgPerm.status;
    servicesEnabled = Boolean(services);
  } catch (_) {}

  const regions = verified?.regions || [];
  const registered = Boolean(verified?.isRegistered);
  const started = Boolean(verified?.isStarted);

  return {
    engine: 'js_fallback',
    taskRegistered: registered,
    geofencesStarted: started,
    activeRegionsCount: regions.length,
    armedNudgesCount: regions.length,
    totalSenderNudges: regions.length,
    pendingOutboxCount: 0,
    foregroundPermission: fgStatus,
    backgroundPermission: bgStatus,
    locationServicesEnabled: servicesEnabled,
    wasForceStoppedPreviously: false,
    lastError: verified?.error || '',
    statusMessage:
      registered && started
        ? 'Geofences active and monitoring'
        : registered && !started
        ? 'Task registered but geofences not started'
        : 'Idle — no active sender geofences registered',
    systemReadiness: readiness,
  };
}

export async function verifyAndReRegisterGeofences() {
  const diag = await getGeofenceDiagnostics();
  if (diag.geofencesStarted) {
    return { success: true, reason: 'ok' };
  }
  try {
    const cached = await AsyncStorage.getItem(GEOFENCE_NUDGES_STORAGE_KEY);
    if (cached) {
      const nudges = JSON.parse(cached);
      if (Array.isArray(nudges) && nudges.length > 0) {
        const res = await registerGeofencesForNudges(nudges, () => true, false);
        return { success: res.success > 0, reason: res.reason || 're-registered' };
      }
    }
  } catch (_) {}
  return { success: false, reason: diag.lastError || 'no-active-nudges' };
}
