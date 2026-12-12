import { NativeModules, NativeEventEmitter, Platform } from 'react-native';
import { getAuth } from '../firebase';

const { NudgrNativeModule } = NativeModules;
const eventEmitter = NudgrNativeModule ? new NativeEventEmitter(NudgrNativeModule) : null;

export const NATIVE_CALLS_CHANNEL_ID = NudgrNativeModule?.callsChannelId || 'nudgr_calls_v5';

// null means an older/non-Android build needs the existing Expo fallback.
export async function showNativeIncomingNotification({
  nudgeId,
  triggerId = '',
  senderName = 'Someone',
  message = 'Incoming Nudgr',
  recipientUid = getAuth().currentUser?.uid || '',
  expiresAt = Date.now() + 300000,
}) {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.showIncomingNotification) return null;
  return NudgrNativeModule.showIncomingNotification(nudgeId, triggerId, senderName, message, recipientUid, Number(expiresAt));
}

export const setNativeLockscreenAllowed = (allowed) => NudgrNativeModule?.setLockscreenAllowed?.(allowed);
export const clearNativeAccountState = () => NudgrNativeModule?.clearAccountState?.();
export const flushNativeReceipts = () => NudgrNativeModule?.flushReceipts?.();

export async function getNativeIncomingState(nudgeId = null) {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.getIncomingState) return null;
  return NudgrNativeModule.getIncomingState(nudgeId);
}

export async function recordNativeIncoming(
  nudgeId,
  triggerId = '',
  senderName = '',
  recipientUid = getAuth().currentUser?.uid || '',
  expiresAt = Date.now() + 300000
) {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.recordIncoming) return false;
  return NudgrNativeModule.recordIncoming(nudgeId, triggerId, senderName, recipientUid, Number(expiresAt));
}

export async function setNativeIncomingState(nudgeId, state, senderName = '') {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.setIncomingState) return;
  await NudgrNativeModule.setIncomingState(nudgeId, state, senderName);
}

export async function getInitialNativeAction() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.getInitialAction) {
    return null;
  }
  try {
    return await NudgrNativeModule.getInitialAction();
  } catch (e) {
    console.warn('[NATIVE_NOTIF_BRIDGE] Error getting initial action:', e?.message || e);
    return null;
  }
}

export async function clearInitialNativeAction() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.clearInitialAction) {
    return;
  }
  try {
    await NudgrNativeModule.clearInitialAction();
  } catch (e) {
    console.warn('[NATIVE_NOTIF_BRIDGE] Error clearing initial action:', e?.message || e);
  }
}

export async function isNativeNotificationActive(nudgeId) {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.isNotificationActive || !nudgeId) {
    return false;
  }
  try {
    return await NudgrNativeModule.isNotificationActive(nudgeId);
  } catch (_) {
    return false;
  }
}

export async function dismissNativeNotification(nudgeId) {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.dismissNotification || !nudgeId) {
    return;
  }
  try {
    await NudgrNativeModule.dismissNotification(nudgeId);
  } catch (e) {
    console.warn('[NATIVE_NOTIF_BRIDGE] Error dismissing native notification:', e?.message || e);
  }
}

export async function getNativeSystemReadiness() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.getSystemReadiness) {
    return null;
  }
  try {
    return await NudgrNativeModule.getSystemReadiness();
  } catch (_) {
    return null;
  }
}

export async function openNativeFullScreenSettings() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.openFullScreenIntentSettings) return false;
  return NudgrNativeModule.openFullScreenIntentSettings();
}

export async function openNativeBatterySettings() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.openBatteryOptimizationSettings) return false;
  return NudgrNativeModule.openBatteryOptimizationSettings();
}

export async function openNativeCallChannelSettings() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.openCallChannelSettings) return false;
  return NudgrNativeModule.openCallChannelSettings();
}

export async function openNativeOemBackgroundSettings() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.openOemBackgroundSettings) return false;
  return NudgrNativeModule.openOemBackgroundSettings();
}

export async function acknowledgeNativeForceStopWarning() {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.acknowledgeForceStopWarning) return false;
  return NudgrNativeModule.acknowledgeForceStopWarning();
}

export async function scheduleNativeLockedScreenRingTest(delaySeconds = 10) {
  if (Platform.OS !== 'android' || !NudgrNativeModule?.scheduleNativeIncomingSelfTest) return false;
  return NudgrNativeModule.scheduleNativeIncomingSelfTest(
    Number(delaySeconds),
    'Nudgr Ring Test',
    'Lock your screen now to verify your phone ringtone & full-screen alert'
  );
}

export function addNativeActionListener(callback) {
  if (!eventEmitter || Platform.OS !== 'android') {
    return () => {};
  }
  const subscription = eventEmitter.addListener('onNudgrNativeAction', (event) => {
    console.log('[NATIVE_NOTIF_BRIDGE] Received onNudgrNativeAction:', JSON.stringify(event));
    if (callback) {
      callback(event);
    }
  });
  return () => {
    subscription.remove();
  };
}
