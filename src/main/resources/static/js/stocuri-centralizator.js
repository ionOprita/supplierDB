import {GROUP_NAMES} from './stock-groups.js';
import {appendForecastConfidence, forecastConfidence, forecastDetails} from './stock-forecast.js';

const API = '/app/stocuri';
const numberFormat = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 0, signDisplay: 'negative'});
const monthHeader = calendarFormat({month: 'short', year: 'numeric'});
const monthYear = calendarFormat({month: 'long', year: 'numeric'});
const dayMonth = calendarFormat({day: 'numeric', month: 'long'});
const fullDate = calendarFormat({day: 'numeric', month: 'long', year: 'numeric'});
const names = new Intl.Collator('ro', {numeric: true, sensitivity: 'base'});

function calendarFormat(options) {
  return new Intl.DateTimeFormat('ro-RO', {...options, timeZone: 'UTC'});
}

function date(value) {
  return new Date(value + 'T00:00:00Z');
}

export function dailyDetail(estimate, asOf) {
  const {status, earliest, latest} = estimate;
  if (status === 'covered') return 'Stocul zilnic estimat rămâne pozitiv până la sfârșitul proiecției.';
  if (!earliest) return 'Date insuficiente pentru estimarea zilnică.';
  const displayDay = value => (value.slice(0, 4) === asOf.slice(0, 4) ? dayMonth : fullDate).format(date(value));
  if (status === 'date') return 'Prima zi estimată cu stoc zero sau negativ este ' + displayDay(earliest) + '.';
  if (status === 'possible') {
    return 'Prima lipsă de stoc poate apărea pe ' + displayDay(earliest) + '. O intrare la timp o poate evita.';
  }
  if (status === 'range' && latest) {
    return 'Cu intrări târzii, prima epuizare ar fi pe ' + displayDay(earliest) +
      '. Cu intrări timpurii, ar fi pe ' + displayDay(latest) + '.';
  }
  return 'Date insuficiente pentru estimarea zilnică.';
}

export function depletionMonthLabel(product) {
  if (product.depletionMonth) return monthYear.format(date(product.depletionMonth + '-01'));
  return product.monthlyCoverageComplete ? '—' : 'Date insuficiente';
}

export function highDemandWarning(product) {
  if (product.highDemandAttention === true) {
    const month = product.highDemandDepletionMonth;
    return {state: 'risk', label: month ? 'Risc · ' + monthHeader.format(date(month + '-01')) : 'Risc',
      details: month ? 'Primul sold lunar negativ la cerere ridicată · ' + monthYear.format(date(month + '-01')) + '.'
        : 'Risc de sold negativ până la luna SEA, inclusiv.'};
  }
  if (product.highDemandAttention === false) {
    return {state: 'covered', label: '—', details: product.continueToSell === false
      ? 'Produsul este marcat ca necontinuat.' : 'Cu cerere ridicată, soldul lunar rămâne cel puțin zero până la luna SEA.'};
  }
  return {state: 'unknown', label: '—', details: 'Date insuficiente pentru evaluarea cererii ridicate.'};
}

const markerTitles = {
  Azi: 'Luna curentă',
  AIR: 'Sosirea estimată în stoc pentru o comandă plasată azi, transportată cu avionul.',
  RAIL: 'Sosirea estimată în stoc pentru o comandă plasată azi, transportată cu trenul.',
  SEA: 'Sosirea estimată în stoc pentru o comandă plasată azi, transportată cu vaporul.',
  BF: 'Black Friday'
};
const transportPriority = ['SEA', 'AIR', 'RAIL'];
const attentionRule = 'Produsul se continuă și are cel puțin un sold lunar negativ între luna curentă și luna SEA, inclusiv.';
const highDemandRule = 'Risc de sold negativ până la luna SEA când cererea este cu cel puțin 30% peste estimarea de bază.';

function describe(cell, text) {
  cell.title = text;
  cell.setAttribute('aria-description', text);
  cell.tabIndex = 0;
}

export function compareProducts(a, b) {
  const first = a.depletion.earliest;
  const second = b.depletion.earliest;
  if (first !== second) {
    if (!first) return 1;
    if (!second) return -1;
    return first < second ? -1 : 1;
  }
  return names.compare(a.name, b.name) || names.compare(a.pnk ?? '', b.pnk ?? '') || names.compare(a.category, b.category);
}

async function read(path, signal) {
  const response = await fetch(path, {signal, headers: {Accept: 'application/json'}});
  if (response.redirected && new URL(response.url).pathname === '/') {
    throw new Error('Sesiunea a expirat. Autentifică-te din nou pentru a vedea stocurile.');
  }
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || 'Nu s-au putut încărca datele (HTTP ' + response.status + ').');
  }
  return response.json();
}

function render(table, {asOf, months, markers, products}) {
  const header = document.createElement('tr');
  function heading(title) {
    const th = document.createElement('th');
    th.scope = 'col';
    th.textContent = title;
    header.append(th);
    return th;
  }
  heading('Produs');
  heading('Atenție!').title = attentionRule;
  heading('Cerere ridicată').title = highDemandRule;
  heading('Luna epuizării').title = 'Prima lună, începând de azi, cu stoc negativ la sfârșitul lunii.';
  const columns = months.map(month => {
    const monthMarkers = markers[month] ?? [];
    const transport = transportPriority.find(marker => monthMarkers.includes(marker));
    return {month, monthMarkers, transport};
  });
  for (const {month, monthMarkers, transport} of columns) {
    const th = heading(monthHeader.format(date(month + '-01')));
    th.dataset.month = month;
    if (transport) th.dataset.transport = transport;
    if (!monthMarkers.length) continue;
    const labels = document.createElement('div');
    labels.className = 'centralizer-markers';
    for (const marker of monthMarkers) {
      const label = document.createElement('span');
      label.dataset.marker = marker;
      label.textContent = marker;
      label.title = markerTitles[marker];
      label.setAttribute('aria-label', marker + '. ' + label.title);
      labels.append(label);
    }
    th.append(labels);
  }
  table.tHead.replaceChildren(header);

  const body = document.createDocumentFragment();
  for (const product of [...products].sort(compareProducts)) {
    const row = document.createElement('tr');
    row.dataset.pnk = product.pnk ?? '';
    const identity = document.createElement('th');
    identity.scope = 'row';
    identity.textContent = product.name;
    if (product.pnk) {
      const code = document.createElement('small');
      code.textContent = product.pnk;
      identity.append(code);
    }
    const continuation = product.continueToSell == null ? 'Necunoscut' : product.continueToSell ? 'Da' : 'Nu';
    describe(identity, [product.category, 'Continuăm cu produsul? ' + continuation].filter(Boolean).join(' · '));
    row.append(identity);

    const attention = row.insertCell();
    attention.dataset.attention = product.attention == null ? 'unknown' : String(product.attention);
    if (product.attention === true) {
      attention.textContent = '⚑';
      describe(attention, attentionRule);
    } else if (product.attention == null) {
      attention.textContent = '—';
      describe(attention, 'Date insuficiente pentru verificarea atenționării.');
    }
    const warning = highDemandWarning(product);
    const highDemand = row.insertCell();
    highDemand.dataset.metric = 'highDemandRisk';
    highDemand.dataset.risk = warning.state;
    highDemand.textContent = warning.label;
    describe(highDemand, warning.details);
    const estimate = row.insertCell();
    estimate.dataset.metric = 'depletionMonth';
    estimate.dataset.status = product.depletion.status;
    estimate.textContent = depletionMonthLabel(product);
    const monthlyHelp = !product.depletionMonth && product.monthlyCoverageComplete
      ? 'Nicio lună cu stoc final negativ în proiecție. ' : '';
    describe(estimate, monthlyHelp + dailyDetail(product.depletion, asOf));
    columns.forEach(({month, transport}, index) => {
      const cell = row.insertCell();
      const value = product.balances[index];
      cell.dataset.month = month;
      if (transport) cell.dataset.transport = transport;
      cell.textContent = value == null ? '—' : numberFormat.format(value);
      cell.classList.toggle('depleted', value != null && value < 0);
      const scenario = product.scenarios?.[index];
      if (scenario) {
        const details = forecastDetails(scenario);
        if (scenario.demand != null) details.unshift('Vânzări estimate · ' + numberFormat.format(scenario.demand) + ' buc.');
        if (value == null) details.unshift('Stoc necunoscut');
        if (details.length) {
          cell.dataset.forecastDetails = '';
          describe(cell, details.join('\n'));
        }
        appendForecastConfidence(cell, scenario.forecast, true);
      } else if (value == null) cell.title = 'Stoc necunoscut';
    });
    body.append(row);
  }
  table.tBodies[0].replaceChildren(body);
}

function main() {
  const group = document.getElementById('centralizerGroup');
  const notice = document.getElementById('centralizerNotice');
  const retry = document.getElementById('centralizerRetry');
  const grid = document.getElementById('centralizerGrid');
  const table = document.getElementById('centralizerTable');
  const forecastLegend = document.getElementById('centralizerForecastLegend');
  let controller;

  function message(text, retryAction) {
    notice.textContent = text;
    notice.toggleAttribute('data-error', Boolean(retryAction));
    retry.hidden = !retryAction;
    retry.onclick = retryAction ?? null;
  }

  async function loadGroup() {
    controller?.abort();
    const active = new AbortController();
    controller = active;
    const url = new URL(location.href);
    url.searchParams.set('group', group.value);
    history.replaceState(null, '', url);
    grid.hidden = true;
    forecastLegend.hidden = true;
    message('Se încarcă stocurile…');
    try {
      const report = await read(API + '/' + encodeURIComponent(group.value) + '/centralizator', active.signal);
      if (active.signal.aborted) return;
      render(table, report);
      grid.hidden = !report.products.length;
      forecastLegend.hidden = !report.products.some(product => product.scenarios?.some(scenario =>
        forecastConfidence(scenario?.forecast)));
      message(grid.hidden ? 'Grupul nu are produse active în stocuri.' : '');
    } catch (error) {
      if (!active.signal.aborted) message(error.message, loadGroup);
    }
  }

  async function loadGroups() {
    message('Se încarcă grupurile…');
    try {
      const categories = await read(API + '/categories');
      const keys = [...new Set(categories.map(category => category.group))];
      if (!keys.length) {
        message('Nu există categorii de stocuri încărcate.');
        return;
      }
      const preferred = new URL(location.href).searchParams.get('group');
      group.replaceChildren(...keys.map(key => new Option(GROUP_NAMES[key] ?? key, key)));
      group.value = keys.includes(preferred) ? preferred : keys.includes('S') ? 'S' : keys[0];
      group.disabled = false;
      await loadGroup();
    } catch (error) {
      message(error.message, loadGroups);
    }
  }
  group.addEventListener('change', loadGroup);
  window.addEventListener('pageshow', event => { if (event.persisted && group.value) loadGroup(); });
  loadGroups();
}

if (typeof document !== 'undefined' && document.getElementById('stockCentralizer')) main();
