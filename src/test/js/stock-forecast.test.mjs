import assert from 'node:assert/strict';
import test from 'node:test';
import {forecastConfidence, forecastDetails} from '../../main/resources/static/js/stock-forecast.js';

test('forecast details retain zero demand, signed withdrawals, and the period of the market evidence', () => {
  const forecast = {confidence: 'yellow', basis: 'seasonal', lower: 0, upper: 26, highDemand: 30,
    lastYearSales: 0, recentMarketUnits: 120, priorMarketUnits: 80, rank: 4, productShare: 0.125,
    marketAsOf: '2026-07'};
  const lines = forecastDetails({forecast, prudent: -5, optimistic: 0, imports: 40, withdrawals: -10});
  assert.deepEqual(lines, [
    'Încredere în estimare · Moderată',
    'Baza estimării · Vânzările proprii din aceeași lună a anului trecut',
    'Interval estimat de vânzări · 0–26 buc.',
    'Vânzări în scenariul de cerere ridicată · 30 buc.',
    'Vânzări proprii în aceeași lună anul trecut · 0 buc.',
    'Ultima lună de piață disponibilă · iulie 2026',
    'Piață în cele 3 luni comparabile · 120 față de 80 buc. anul trecut',
    'Rang PNK după vânzări · 4',
    'Cotă PNK în categorie · 12,5\u00a0%',
    'Importuri incluse · 40 buc.',
    'Retrageri · -10 buc.',
    'Sold la cerere ridicată · -5 buc.',
    'Sold la cerere redusă · 0 buc.'
  ]);
});

test('unavailable and manual forecasts have clear confidence labels and no fabricated range', () => {
  assert.deepEqual(forecastDetails({}), []);
  const forecast = {confidence: 'manual', basis: 'manual_forecast', lower: 20, upper: 20, highDemand: 20};
  assert.equal(forecastConfidence(forecast), 'Manual');
  assert.deepEqual(forecastDetails({forecast, prudent: 0, optimistic: 0}), [
    'Încredere în estimare · Manual', 'Baza estimării · Estimare introdusă manual'
  ]);
  assert.deepEqual(forecastDetails({forecast: {confidence: 'red', basis: 'unavailable'}}), [
    'Încredere în estimare · Scăzută', 'Baza estimării · Date insuficiente pentru estimare'
  ]);
});
