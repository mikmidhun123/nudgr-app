import React, { useEffect, useState } from 'react';
import { AppState, Linking, Platform, StyleSheet, Text, TouchableOpacity, View } from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import * as Location from 'expo-location';
import * as Notifications from 'expo-notifications';
import { getGeofenceDiagnostics } from '../location/debugStatus';
import {
  acknowledgeNativeForceStopWarning,
  getNativeSystemReadiness,
  openNativeBatterySettings,
  openNativeCallChannelSettings,
  openNativeFullScreenSettings,
  openNativeOemBackgroundSettings,
} from '../notifications/nativeNotificationBridge';

const OEM_CONFIRMED_KEY = '@nudgr_oem_autostart_confirmed_v2';

/**
 * Role-aware readiness checklist:
 * - Phone B (Receiver with 0 sent Nudgrs) NEVER prompts for foreground or background location.
 * - Surfaces Android 14-16 Full-Screen Intent, muted call channel, battery unrestricted,
 *   prior OS force-stop detection, and Vivo/iQOO/OEM Autostart guidance.
 */
export default function PermissionNotice() {
  const [state, setState] = useState(null);
  const [oemConfirmed, setOemConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    let active = true;
    let generation = 0;

    const refresh = async () => {
      const own = ++generation;
      try {
        const [geoDiag, sysReady, notifPerm, confirmedRaw] = await Promise.all([
          getGeofenceDiagnostics(),
          getNativeSystemReadiness(),
          Notifications.getPermissionsAsync(),
          AsyncStorage.getItem(OEM_CONFIRMED_KEY).catch(() => null),
        ]);
        const hasSenderNudges = (geoDiag?.armedNudgesCount || 0) > 0 || (geoDiag?.totalSenderNudges || 0) > 0;
        let fgPerm = { status: geoDiag?.foregroundPermission || 'granted', canAskAgain: false };
        let bgPerm = { status: geoDiag?.backgroundPermission || 'granted', canAskAgain: false };
        let services = Boolean(geoDiag?.locationServicesEnabled);

        // Strictly check location permissions ONLY when this device owns sender Nudgrs (Phone A)
        if (hasSenderNudges) {
          const [fg, bg, svc] = await Promise.all([
            Location.getForegroundPermissionsAsync(),
            Location.getBackgroundPermissionsAsync(),
            Location.hasServicesEnabledAsync(),
          ]);
          fgPerm = fg;
          bgPerm = bg;
          services = svc;
        }

        if (active && own === generation) {
          setOemConfirmed(confirmedRaw === '1');
          setState({
            hasSenderNudges,
            fgPerm,
            bgPerm,
            services,
            notifPerm,
            sysReady,
          });
        }
      } catch (_) {
        if (active) setError('Unable to check device readiness. Review permissions in Settings.');
      }
    };

    refresh();
    const subscription = AppState.addEventListener('change', (nextState) => {
      if (nextState === 'active') refresh();
    });
    return () => {
      active = false;
      subscription.remove();
    };
  }, [busy]);

  if (!state && !error) return null;

  const sys = state?.sysReady;
  const forceStopped = Boolean(sys?.wasForceStoppedPreviously);
  const notificationsMissing = state && (state.notifPerm.status !== 'granted' || sys?.notificationsEnabled === false);
  const channelMuted = Boolean(
    sys?.callsChannelMuted || sys?.callsChannelSilent || sys?.callsChannelLowImportance
  );
  const fsiMissing = Platform.OS === 'android' && sys && sys.fullScreenAllowed === false;
  const batteryRestricted = Platform.OS === 'android' && sys && sys.batteryUnrestricted === false;
  const oemAutostartNeeded = Platform.OS === 'android' && Boolean(sys?.isAggressiveOem) && !oemConfirmed;
  const senderLocationMissing = Boolean(
    state?.hasSenderNudges && (!state.services || state.bgPerm.status !== 'granted' || state.fgPerm.status !== 'granted')
  );

  if (
    !forceStopped &&
    !notificationsMissing &&
    !channelMuted &&
    !fsiMissing &&
    !batteryRestricted &&
    !oemAutostartNeeded &&
    !senderLocationMissing &&
    !error
  ) {
    return null;
  }

  const runAction = async (kind) => {
    setBusy(true);
    setError('');
    try {
      if (kind === 'settings') {
        await Linking.openSettings();
      } else if (kind === 'forceStop') {
        await acknowledgeNativeForceStopWarning();
        await openNativeOemBackgroundSettings();
      } else if (kind === 'notifications') {
        if (state?.notifPerm?.canAskAgain) await Notifications.requestPermissionsAsync();
        else await Linking.openSettings();
      } else if (kind === 'channel') {
        await openNativeCallChannelSettings();
      } else if (kind === 'fsi') {
        await openNativeFullScreenSettings();
      } else if (kind === 'battery') {
        await openNativeBatterySettings();
      } else if (kind === 'oemOpen') {
        await openNativeOemBackgroundSettings();
      } else if (kind === 'oemConfirm') {
        await AsyncStorage.setItem(OEM_CONFIRMED_KEY, '1');
        setOemConfirmed(true);
      } else if (kind === 'location' && state?.hasSenderNudges) {
        if (!state.services && Platform.OS === 'android') {
          await Linking.sendIntent('android.settings.LOCATION_SOURCE_SETTINGS');
        } else if (state.fgPerm.status !== 'granted') {
          if (state.fgPerm.canAskAgain) await Location.requestForegroundPermissionsAsync();
          else await Linking.openSettings();
        } else if (state.bgPerm.canAskAgain) {
          await Location.requestBackgroundPermissionsAsync();
        } else {
          await Linking.openSettings();
        }
      }
    } catch (_) {
      setError('Open app settings to enable this option, then return to Nudgr.');
    } finally {
      setBusy(false);
    }
  };

  return (
    <View style={styles.card}>
      <Text style={styles.title}>Check background alert readiness</Text>

      {forceStopped && (
        <View style={styles.row}>
          <Text style={styles.body}>
            Your phone force-stopped Nudgr earlier — background alerts were paused until you reopened the app. Allow Autostart & Unrestricted battery.
          </Text>
          <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('forceStop')}>
            <Text style={styles.action}>Fix background restriction</Text>
          </TouchableOpacity>
        </View>
      )}

      {notificationsMissing && (
        <View style={styles.row}>
          <Text style={styles.body}>Notifications are off. Incoming Nudgr alerts need notification access.</Text>
          <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('notifications')}>
            <Text style={styles.action}>Enable notifications</Text>
          </TouchableOpacity>
        </View>
      )}

      {channelMuted && (
        <View style={styles.row}>
          <Text style={styles.body}>
            The Incoming Calls channel is muted, silent, or set below High importance in Android settings. Restore ringtone + pop-up alerts so Nudgr rings like a call.
          </Text>
          <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('channel')}>
            <Text style={styles.action}>Fix call ringtone channel</Text>
          </TouchableOpacity>
        </View>
      )}

      {senderLocationMissing && (
        <View style={styles.row}>
          <Text style={styles.body}>
            {!state.services
              ? 'Device Location (GPS) is off. Turn on Location so your arrival Nudgrs can fire.'
              : "Select 'Allow all the time' and keep 'Precise location' on so arrival alerts work with the screen off."}
          </Text>
          <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('location')}>
            <Text style={styles.action}>{!state.services ? 'Turn on Location' : "Allow 'All the time'"}</Text>
          </TouchableOpacity>
        </View>
      )}

      {fsiMissing && (
        <View style={styles.row}>
          <Text style={styles.body}>
            Full-screen lockscreen alerts are off on Android 14+. Enable them so incoming Nudgrs open over your lock screen.
          </Text>
          <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('fsi')}>
            <Text style={styles.action}>Allow full-screen alerts</Text>
          </TouchableOpacity>
        </View>
      )}

      {batteryRestricted && (
        <View style={styles.row}>
          <Text style={styles.body}>
            Set Nudgr battery usage to Unrestricted so swiping from Recents does not delay arrival or incoming alerts.
          </Text>
          <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('battery')}>
            <Text style={styles.action}>Set Unrestricted battery</Text>
          </TouchableOpacity>
        </View>
      )}

      {oemAutostartNeeded && (
        <View style={styles.row}>
          <Text style={styles.body}>
            On {sys?.manufacturer || 'this phone'}, enable Autostart + High background power consumption for Nudgr, and Lock 🔒 the Nudgr card in Recent Apps (swipe down on Nudgr in Recents) so swiping Clear All does not force-stop OS geofences.
          </Text>
          <View style={styles.inlineActions}>
            <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('oemOpen')}>
              <Text style={styles.action}>Open OEM settings</Text>
            </TouchableOpacity>
            <TouchableOpacity accessibilityRole="button" disabled={busy} onPress={() => runAction('oemConfirm')}>
              <Text style={styles.secondaryAction}>I enabled & locked it</Text>
            </TouchableOpacity>
          </View>
        </View>
      )}

      {!!error && (
        <Text style={styles.body} onPress={() => runAction('settings')}>
          {error}
        </Text>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  card: { backgroundColor: '#FFF9ED', borderRadius: 18, padding: 16, marginBottom: 18, borderWidth: 1, borderColor: '#F2E6C8' },
  title: { fontSize: 14, fontWeight: '700', color: '#4B3D28' },
  row: { marginTop: 9 },
  body: { fontSize: 13, color: '#675B48', lineHeight: 19 },
  inlineActions: { flexDirection: 'row', alignItems: 'center', gap: 18 },
  action: { fontSize: 13, color: '#6553B3', fontWeight: '700', paddingVertical: 9 },
  secondaryAction: { fontSize: 13, color: '#64748B', fontWeight: '600', paddingVertical: 9 },
});
