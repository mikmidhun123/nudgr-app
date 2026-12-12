import AsyncStorage from '@react-native-async-storage/async-storage';
import { NativeModules, Platform } from 'react-native';

const isQa = Boolean(NativeModules?.NudgrNativeModule?.qaBuild);
const RUNTIME_STATUS_KEY = isQa ? '@nudgr_runtime_status_qa' : '@nudgr_runtime_status';
const MAX_ENTRIES = 250;

let writeChain = Promise.resolve();
const serialize = (fn) => {
  const next = writeChain.then(fn);
  writeChain = next.catch(() => {});
  return next;
};

/**
 * Durable trace for events across both native Android background entrypoints and JS.
 * On Android, delegates directly to thread-safe NudgrTraceStore via NudgrNativeModule so
 * cold-start BroadcastReceiver, WorkManager, and FCM events live in one unified ring buffer.
 */
export async function recordRuntimeStatus(stage, message, details = {}) {
  const entry = {
    tsMs: Date.now(),
    at: new Date().toISOString(),
    side: details?.side || 'js',
    stage,
    outcome: details?.outcome || 'OK',
    reasonCode: details?.reasonCode || 'NONE',
    message,
    details,
  };

  console.log(`[NUDGR_STATUS] ${stage}: ${message}`, details);

  if (Platform?.OS === 'android' && typeof NativeModules?.NudgrNativeModule?.recordTrace === 'function') {
    try {
      await NativeModules.NudgrNativeModule.recordTrace(stage, String(message || ''), JSON.stringify(details || {}));
      return entry;
    } catch (err) {
      console.warn('[NUDGR_STATUS] Native trace write fallback:', err?.message || err);
    }
  }

  await serialize(async () => {
    try {
      const raw = await AsyncStorage.getItem(RUNTIME_STATUS_KEY);
      const previous = raw ? JSON.parse(raw) : [];
      const entries = Array.isArray(previous) ? previous : [];
      entries.unshift(entry);
      await AsyncStorage.setItem(RUNTIME_STATUS_KEY, JSON.stringify(entries.slice(0, MAX_ENTRIES)));
    } catch (error) {
      console.warn('[NUDGR_STATUS] Could not persist diagnostic:', error?.message || error);
    }
  });
  return entry;
}

export async function getRuntimeStatuses() {
  if (Platform?.OS === 'android' && typeof NativeModules?.NudgrNativeModule?.getTraceEntries === 'function') {
    try {
      const json = await NativeModules.NudgrNativeModule.getTraceEntries();
      const parsed = json ? JSON.parse(json) : [];
      if (Array.isArray(parsed)) return parsed;
    } catch (_) {}
  }
  try {
    const raw = await AsyncStorage.getItem(RUNTIME_STATUS_KEY);
    const entries = raw ? JSON.parse(raw) : [];
    return Array.isArray(entries) ? entries : [];
  } catch (_) {
    return [];
  }
}

export async function clearRuntimeStatuses() {
  if (Platform?.OS === 'android' && typeof NativeModules?.NudgrNativeModule?.clearTraceEntries === 'function') {
    try {
      await NativeModules.NudgrNativeModule.clearTraceEntries();
    } catch (_) {}
  }
  await serialize(async () => {
    await AsyncStorage.removeItem(RUNTIME_STATUS_KEY);
  });
}
