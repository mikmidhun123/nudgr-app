const assert = require('node:assert/strict');
const { test } = require('node:test');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const babel = require('@babel/core');

const root = path.resolve(__dirname, '..');
const golden = JSON.parse(fs.readFileSync(path.join(__dirname, 'fixtures', 'trigger-policy-golden.json'), 'utf8'));

function loadJs(file, mocks = {}) {
  const mod = { exports: {} };
  const code = babel.transformSync(fs.readFileSync(path.join(root, file), 'utf8'), {
    babelrc: false,
    configFile: false,
    plugins: ['@babel/plugin-transform-modules-commonjs'],
  }).code;
  vm.runInNewContext(code, {
    module: mod,
    exports: mod.exports,
    __DEV__: false,
    console: { log() {}, warn() {}, error() {} },
    Date,
    Math,
    Number,
    String,
    Boolean,
    Array,
    Object,
    Set,
    Map,
    Promise,
    JSON,
    require(name) {
      if (Object.hasOwn(mocks, name)) return mocks[name];
      throw new Error(`Unmocked dependency in ${file}: ${name}`);
    },
  });
  return mod.exports;
}

const geo = loadJs('src/location/geoUtils.js');
const nudges = loadJs('src/db/nudges.js', {
  '../firebase': {
    getApp: () => ({}),
    getAuth: () => ({ currentUser: null }),
    getFirestore: () => ({}),
    getServerTimestamp: () => 'ts',
    isQaBuild: false,
  },
});
const triggers = loadJs('src/db/triggers.js', {
  '../firebase': {
    getAuth: () => ({ currentUser: null }),
    getFirestore: () => ({}),
    getServerTimestamp: () => 'ts',
  },
  './nudges': nudges,
  '../location/geoUtils': geo,
});

test('golden trigger IDs match deterministic 60s-bucketed FNV-1a vectors', () => {
  for (const c of golden.triggerIds) {
    assert.equal(triggers.generateTriggerEventId(c.nudgeId, c.enterTimeMs), c.expected, c.name);
  }
});

test('golden calendar dayIndex and localDateKey match across positive and negative UTC offsets', () => {
  for (const c of golden.calendar) {
    assert.equal(geo.localDayIndex(c.nowMs, c.tzOffsetMinutes), c.expectedDayIndex, `${c.name}: dayIndex`);
    assert.equal(geo.localDateKey(new Date(c.nowMs), c.tzOffsetMinutes), c.expectedDateKey, `${c.name}: dateKey`);
  }
});

test('golden geometry tolerance and exit hysteresis match expected results', () => {
  for (const c of golden.geometry) {
    const coords = { latitude: c.latitude, longitude: c.longitude, accuracy: c.accuracyMeters };
    assert.equal(
      geo.isWithinRadiusWithTolerance(c.nudge, coords, c.isMatchingRegion),
      c.expectedInsideWithTolerance,
      `${c.name}: insideWithTolerance`
    );
    assert.equal(
      geo.hasExitedRadiusWithHysteresis(c.nudge, coords),
      c.expectedExitedWithHysteresis,
      `${c.name}: exitedWithHysteresis`
    );
  }
});

test('golden eligibility vectors match isNudgeActive, scheduleAllows, and canTriggerByRepeatPolicy', () => {
  for (const c of golden.eligibility) {
    const nudge = {
      ...c.nudge,
      ...(typeof c.nudge.lastTriggeredAtMs === 'number' ? { lastTriggeredAt: c.nudge.lastTriggeredAtMs } : {}),
    };
    const now = new Date(c.nowMs);
    assert.equal(nudges.isNudgeActive(nudge, now, c.tzOffsetMinutes), c.expectedActive, `${c.name}: active`);
    assert.equal(geo.scheduleAllows(nudge, now, c.tzOffsetMinutes), c.expectedScheduleAllows, `${c.name}: schedule`);
    assert.equal(
      geo.canTriggerByRepeatPolicy(nudge, now, c.insideZone, c.tzOffsetMinutes),
      c.expectedRepeatAllows,
      `${c.name}: repeat`
    );
  }
});
