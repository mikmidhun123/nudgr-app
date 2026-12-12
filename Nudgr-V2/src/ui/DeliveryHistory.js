import React, { useEffect, useState } from 'react';
import { Text, View } from 'react-native';
import { getFirestore } from '../firebase';
import { subscribeTriggerEvents } from '../db/triggers';
import { timestampMillis } from '../runtime/incoming';

function DeliveryAttempt({ nudgeId, event }) {
  const [receipts, setReceipts] = useState([]);
  useEffect(
    () =>
      getFirestore()
        .collection('nudges')
        .doc(nudgeId)
        .collection('triggerEvents')
        .doc(event.id)
        .collection('receipts')
        .onSnapshot(
          (snapshot) => setReceipts(snapshot.docs.map((doc) => doc.data())),
          () => setReceipts([])
        ),
    [nudgeId, event.id]
  );

  const time = timestampMillis(event.createdAt || event.triggeredAt);
  const ageMs = time ? Date.now() - time : 0;
  const accepted = event.status === 'FCM_SENT' || event.fcmSuccessCount > 0;
  const stalledCreated = event.status === 'CREATED' && ageMs > 20000;

  const transport = accepted
    ? "Dispatched to recipient's phone"
    : event.status === 'EXPIRED'
    ? 'Expired before delivery (5m window)'
    : event.status === 'FCM_FAILED'
    ? 'Server could not deliver push alert'
    : stalledCreated
    ? 'Saved to server · Waiting on Cloud Function (verify backend deploy)'
    : 'Saved to server · Dispatching alert...';

  const actions = receipts
    .map(
      (receipt) =>
        ({
          RECEIVED: "Ringing on recipient's phone",
          ANSWERED: 'Answered',
          DECLINED: 'Declined',
          MISSED: 'Missed (rang 30s)',
        })[receipt.state]
    )
    .filter(Boolean);

  return (
    <View style={{ marginTop: 12 }}>
      <Text style={{ color: '#64748B', fontSize: 12 }}>
        {time ? new Date(time).toLocaleString() : 'Arrival'}
      </Text>
      <Text style={{ color: '#334155', fontSize: 13, marginTop: 4 }}>
        {transport}
        {event.deliveryPending ? ' · Retry queued' : ''}
      </Text>
      <Text style={{ color: '#64748B', fontSize: 12, marginTop: 4 }}>
        {actions.length ? actions.join(' · ') : 'Waiting for recipient device receipt'}
      </Text>
      {event.error && (
        <Text style={{ color: '#B45309', fontSize: 12, marginTop: 4 }}>
          Reason: {String(event.error).replaceAll('_', ' ').toLowerCase()}
        </Text>
      )}
    </View>
  );
}

export default function DeliveryHistory({ nudgeId }) {
  const [events, setEvents] = useState([]);
  const [unavailable, setUnavailable] = useState(false);
  useEffect(
    () =>
      subscribeTriggerEvents(
        nudgeId,
        (list) => {
          setEvents(list.slice(0, 10));
          setUnavailable(false);
        },
        () => setUnavailable(true)
      ),
    [nudgeId]
  );

  return (
    <View style={{ marginTop: 22, padding: 20, borderRadius: 18, backgroundColor: '#FFFFFF' }}>
      <Text style={{ fontSize: 12, fontWeight: '700', color: '#64748B', letterSpacing: 1 }}>
        DELIVERY HISTORY
      </Text>
      {!events.length && (
        <Text style={{ fontSize: 13, color: '#64748B', marginTop: 12 }}>
          {unavailable ? 'History unavailable — verify Firestore rules deployment.' : 'No arrivals yet.'}
        </Text>
      )}
      {events.map((event) => (
        <DeliveryAttempt key={event.id} nudgeId={nudgeId} event={event} />
      ))}
    </View>
  );
}
