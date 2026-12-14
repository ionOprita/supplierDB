const units = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 0, signDisplay: 'negative'});
const signedUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 0, signDisplay: 'exceptZero'});
const share = new Intl.NumberFormat('ro-RO', {style: 'percent', maximumFractionDigits: 2});
const monthFormat = new Intl.DateTimeFormat('ro-RO', {month: 'long', year: 'numeric', timeZone: 'UTC'});

const confidenceLabels = new Map([
  ['green', 'Ridicată'], ['yellow', 'Moderată'], ['red', 'Scăzută'], ['manual', 'Manual']
]);

const basisLabels = new Map([
  ['seasonal', 'Vânzările proprii din aceeași lună a anului trecut'],
  ['seasonal_to_date', 'Vânzările la zi și ritmul aceleiași luni de anul trecut'],
  ['recent_own', 'Media vânzărilor proprii din lunile recente'],
  ['market_trend', 'Raportul volumelor lunare din foaia de stocuri'],
  ['prorated', 'Ritmul vânzărilor din luna curentă'],
  ['fixed', 'Total lunar introdus manual'],
  ['manual_forecast', 'Estimare introdusă manual'],
  ['unavailable', 'Date insuficiente pentru estimare']
]);

export function forecastConfidence(forecast) {
  return confidenceLabels.get(forecast?.confidence) ?? null;
}

export function appendForecastConfidence(cell, forecast, compact = false) {
  const label = forecastConfidence(forecast);
  if (!label) return;
  const indicator = document.createElement('span');
  indicator.className = compact ? 'stock-forecast-dot' : 'stock-forecast-chip';
  indicator.dataset.confidence = forecast.confidence;
  if (compact) indicator.setAttribute('aria-hidden', 'true');
  else indicator.textContent = label;
  cell.append(indicator);
}

export function forecastDetails({forecast, prudent, optimistic, imports, withdrawals}) {
  const details = [];
  const hasRange = forecast?.confidence !== 'manual' && forecast?.lower != null && forecast?.upper != null;
  if (forecast) {
    const confidence = forecastConfidence(forecast);
    if (confidence) details.push('Încredere în estimare · ' + confidence);
    const basis = basisLabels.get(forecast.basis);
    if (basis) details.push('Baza estimării · ' + basis);
    if (hasRange) {
      details.push('Interval estimat de vânzări · ' + units.format(forecast.lower) + '–' + units.format(forecast.upper) + ' buc.');
    }
    if (forecast.highDemand != null && forecast.highDemand !== forecast.upper) {
      details.push('Vânzări în scenariul de cerere ridicată · ' + units.format(forecast.highDemand) + ' buc.');
    }
    if (forecast.lastYearSales != null) {
      details.push('Vânzări proprii în aceeași lună anul trecut · ' + units.format(forecast.lastYearSales) + ' buc.');
    }
    if (forecast.marketAsOf) {
      const month = monthFormat.format(new Date(forecast.marketAsOf + '-01T00:00:00Z'));
      details.push('Ultima lună de piață disponibilă · ' + month);
    }
    if (forecast.recentMarketUnits != null && forecast.priorMarketUnits != null) {
      details.push('Piață în cele 3 luni comparabile · ' + units.format(forecast.recentMarketUnits) +
        ' față de ' + units.format(forecast.priorMarketUnits) + ' buc. anul trecut');
    }
    if (forecast.rank != null) details.push('Rang PNK după vânzări · ' + units.format(forecast.rank));
    if (forecast.productShare != null) details.push('Cotă PNK în categorie · ' + share.format(forecast.productShare));
  }
  if (imports != null) details.push('Importuri incluse · ' + units.format(imports) + ' buc.');
  if (withdrawals != null) details.push('Retrageri · ' + signedUnits.format(withdrawals) + ' buc.');
  if (prudent != null && (prudent !== optimistic || hasRange)) {
    details.push('Sold la cerere ridicată · ' + units.format(prudent) + ' buc.');
  }
  if (optimistic != null && (prudent !== optimistic || hasRange)) {
    details.push('Sold la cerere redusă · ' + units.format(optimistic) + ' buc.');
  }
  return details;
}
