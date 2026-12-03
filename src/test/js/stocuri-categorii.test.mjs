import assert from 'node:assert/strict';
import test from 'node:test';
import {canEnterClosingStock, overviewEnd, shiftMonth, stockState, totalFor, usedSales} from '../../main/resources/static/js/stocuri-categorii.js';

test('sales displayed as stock consumption follow the source of the calculation', () => {
  const point = {actualSales: 0, projectedSales: 32, observedSales: 7, effectiveSales: 9, manualSales: 275};
  assert.equal(usedSales({...point, salesBasis: 'finalized'}), 0);
  assert.equal(usedSales({...point, salesBasis: 'observed'}), 9);
  for (const salesBasis of ['prorated', 'market_trend']) {
    assert.equal(usedSales({...point, salesBasis}), 32);
  }
  assert.equal(usedSales({salesBasis: 'unavailable', manualSales: 275}), null);
});

test('a total containing unknown values stays unknown, and a known zero stays zero', () => {
  const row = value => ({point: {stockEom: value}});
  assert.equal(totalFor([], 'stockEom'), null);
  assert.equal(totalFor([row(10), row(null)], 'stockEom'), null);
  assert.equal(totalFor([row(10), {point: undefined}], 'stockEom'), null);
  assert.equal(totalFor([row(-10), row(10)], 'stockEom'), 0);
});

test('month selection and closing counts respect the calendar including leap years', () => {
  assert.equal(shiftMonth('2026-12', 1), '2027-01');
  assert.equal(shiftMonth('2026-01', -1), '2025-12');
  assert.equal(canEnterClosingStock('2024-02', '2024-02-28'), false);
  assert.equal(canEnterClosingStock('2024-02', '2024-02-29'), true);
  assert.equal(canEnterClosingStock('2025-02', '2025-03-01'), true);
  assert.equal(canEnterClosingStock('2027-01', '2026-12-31'), false);
});

test('the overview includes six future months and stops at the last available month', () => {
  assert.equal(overviewEnd('2026-12', '2030-12'), '2027-06');
  assert.equal(overviewEnd('2026-12', '2027-02'), '2027-02');
  assert.equal(overviewEnd('2030-12', '2030-12'), '2030-12');
});

test('stock risk uses the unrounded balance and thirty days of demand in that calendar month', () => {
  assert.equal(stockState(30, 31, '2027-01'), 'low');
  assert.equal(stockState(30.01, 31, '2027-01'), 'available');
  assert.equal(stockState(30.1, 29, '2024-02'), 'available');
  assert.equal(stockState(30.1, 29, '2025-02'), 'low');
});

test('missing stock is unknown and zero or negative stock takes precedence over the demand rate', () => {
  for (const demand of [null, 0, 60]) {
    assert.equal(stockState(null, demand, '2026-12'), 'unknown');
    assert.equal(stockState(0, demand, '2026-12'), 'depleted');
    assert.equal(stockState(-0.2, demand, '2026-12'), 'deficit');
  }
  assert.equal(stockState(2, null, '2026-12'), 'available');
  assert.equal(stockState(2, 0, '2026-12'), 'available');
});
