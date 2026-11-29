const { test } = require('node:test');
const assert = require('node:assert/strict');
const { restoreWindowBounds, validateBounds, animateWindowBounds } = require('../src/window-bounds.cjs');

test('restored windows remain reachable after display changes and corrupt preferences', () => {
  const area = { x: -1920, y: -200, width: 1920, height: 1080 };
  for (const saved of [null, [], 'invalid', { x: Infinity, y: NaN, width: -4, height: 1 },
    { x: 10000, y: -10000, width: 8000, height: 8000 },
    { x: -1700.8, y: -100.2, width: 1000.7, height: 700.4 }]) {
    const result = restoreWindowBounds(saved, area);
    assert.deepEqual(validateBounds(result), result);
    assert.ok(result.x >= area.x && result.x + result.width <= area.x + area.width);
    assert.ok(result.y >= area.y && result.y + result.height <= area.y + area.height);
  }
  assert.deepEqual(restoreWindowBounds({}, { x: 0, y: 0, width: 640, height: 480 }),
    { x: 0, y: 0, width: 640, height: 480 });
});

test('invalid native rectangles are rejected before Electron receives them', () => {
  for (const change of [{ width: 0 }, { height: -1 }, { x: 2 ** 31 }, { y: NaN }, { x: 1.2 }]) {
    assert.throws(() => validateBounds({ x: 0, y: 0, width: 800, height: 600, ...change }), TypeError);
  }
});

test('animation reaches exact target and handles destroyed windows', async () => {
  const seen = [];
  const target = { x: -120, y: 80, width: 1000, height: 700 };
  const window = { isDestroyed: () => false,
    getBounds: () => ({ x: 0, y: 0, width: 800, height: 600 }), setBounds: b => seen.push(b) };
  await animateWindowBounds(window, target, 20);
  assert.deepEqual(seen.at(-1), target);
  seen.forEach(validateBounds);
  await animateWindowBounds({ isDestroyed: () => true }, target, 20);
});

test('native API errors in timer callbacks reject instead of crashing the main process', async () => {
  const failure = new Error('native setBounds failed');
  const window = { isDestroyed: () => false,
    getBounds: () => ({ x: 0, y: 0, width: 800, height: 600 }), setBounds: () => { throw failure; } };
  await assert.rejects(animateWindowBounds(window, { x: 0, y: 0, width: 900, height: 700 }, 20), failure);
  await assert.rejects(animateWindowBounds(window, { x: NaN, y: 0, width: 900, height: 700 }, 20), TypeError);
  await assert.rejects(animateWindowBounds(window, { x: 0, y: 0, width: 900, height: 700 }, -1), TypeError);
});
