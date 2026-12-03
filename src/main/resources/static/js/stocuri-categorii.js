import {GROUP_NAMES} from './stock-groups.js';

const API = '/app/stocuri';
const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;
const formatUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 2});
const formatMonth = new Intl.DateTimeFormat('ro-RO', {month: 'long', year: 'numeric', timeZone: 'UTC'});
const formatDay = new Intl.DateTimeFormat('ro-RO', {day: 'numeric', month: 'long', timeZone: 'UTC'});
const basisLabels = {
  finalized: 'Comenzi finalizate', prorated: 'Proiecție lunară', market_trend: 'Tendința pieței',
  observed: 'Vânzări verificate', unavailable: 'Date insuficiente'
};
const stockLabels = {employee: 'Inventar verificat', sheet: 'Stoc din foaie', estimated: 'Stoc calculat',
  unavailable: 'Date insuficiente'};

export function shiftMonth(month, offset) {
  const date = new Date(month + '-01T00:00:00Z');
  date.setUTCMonth(date.getUTCMonth() + offset);
  return date.toISOString().slice(0, 7);
}

export function usedSales(point) {
  if (point?.salesBasis === 'observed') return point.effectiveSales;
  if (point?.salesBasis === 'finalized') return point.actualSales;
  return point?.projectedSales ?? null;
}

export function canEnterClosingStock(selected, asOf) {
  const end = new Date(shiftMonth(selected, 1) + '-01T00:00:00Z');
  end.setUTCDate(0);
  return asOf >= end.toISOString().slice(0, 10);
}

// Only complete totals represent a category: an unknown stock balance is different from zero.
export function totalFor(rows, key) {
  if (!rows.length || rows.some(({point}) => point?.[key] == null)) return null;
  return rows.reduce((total, {point}) => total + Number(point[key]), 0);
}

function units(value) {
  return value == null ? '—' : formatUnits.format(value);
}

function monthLabel(month) {
  return formatMonth.format(new Date(month + '-01T00:00:00Z'));
}

function element(tag, value, className) {
  const node = document.createElement(tag);
  if (value != null) node.textContent = value;
  if (className) node.className = className;
  return node;
}

function metric(title, value, note) {
  const block = element('div');
  block.append(element('dt', title), element('dd', units(value)));
  if (note) block.append(element('dd', note, 'sc-note'));
  return block;
}

const columns = ['Produs', 'Vânzări finalizate', 'Vânzări folosite în stoc', 'Inventar la început',
  'Intrări din importuri', 'Retrageri', 'Ajustări', 'Stoc la sfârșitul lunii'];

function productTable(rows, editObservation) {
  const table = element('table');
  table.append(element('caption', 'Mișcări și stoc pe produs (bucăți)', 'sc-accessible'));
  const header = table.createTHead().insertRow();
  for (const title of columns) {
    const th = element('th', title);
    th.scope = 'col';
    header.append(th);
  }
  const body = table.createTBody();
  for (const {product, point} of rows) {
    const row = body.insertRow();
    const name = element('th', product.name || product.pnk);
    name.scope = 'row';
    name.append(element('small', [product.company, product.pnk].filter(Boolean).join(' · ')));
    if (product.withdrawn) name.append(element('small', 'Produs retras', 'sc-retired'));
    if (editObservation && point && product.pnk) {
      const edit = element('button', 'Valori reale', 'sc-edit');
      edit.type = 'button';
      edit.dataset.pnk = product.pnk;
      edit.setAttribute('aria-label', 'Valori reale pentru ' + (product.name || product.pnk));
      edit.addEventListener('click', () => editObservation(product, point));
      name.append(edit);
    }
    row.append(name);
    const basis = point?.salesBasis;
    const values = [point?.actualSales, usedSales(point), point?.openingStock, point?.imports,
      point?.withdrawals, point?.offset, point?.stockEom];
    for (const [index, value] of values.entries()) {
      const cell = row.insertCell();
      cell.dataset.label = columns[index + 1];
      cell.textContent = units(value);
      if (index === 1) {
        cell.append(element('small', basisLabels[basis] || basisLabels.unavailable));
        if (point?.manualSales != null) {
          cell.append(element('small', 'Plan din foaie (comparativ) · ' + units(point.manualSales), 'sc-comparison'));
        }
      }
      if (index === values.length - 1) {
        cell.classList.add('sc-balance');
        if (value < 0) cell.classList.add('sc-negative');
        cell.append(element('small', stockLabels[point?.stockBasis] || stockLabels.unavailable));
        if (point?.stockBasis !== 'estimated' && point?.calculatedClosingStock != null) {
          cell.append(element('small', 'Calculat · ' + units(point.calculatedClosingStock), 'sc-comparison'));
        }
      }
      if (index === 0 && point?.observedSales != null) {
        const observedDate = point.observationSalesDate;
        const measured = observedDate ? 'Verificat la ' + formatDay.format(new Date(observedDate + 'T00:00:00Z')) : 'Verificat';
        cell.append(element('small', measured + ' · ' + units(point.observedSales)));
        if (point.effectiveSales != null && point.effectiveSales !== point.observedSales) {
          cell.append(element('small', 'Cu actualizările ulterioare · ' + units(point.effectiveSales)));
        }
      }
    }
  }
  const wrapper = element('div', null, 'sc-table-wrap');
  wrapper.append(table);
  return wrapper;
}

async function request(path, options = {}) {
  const response = await fetch(path, {...options, headers: {Accept: 'application/json', ...options.headers}});
  if (response.redirected && new URL(response.url).pathname === '/') {
    throw new Error('Sesiunea a expirat. Autentifică-te din nou pentru a vedea stocurile.');
  }
  if (!response.ok) {
    const payload = await response.json().catch(() => ({}));
    const error = new Error(payload.error || 'Cererea nu a reușit (HTTP ' + response.status + ').');
    error.status = response.status;
    throw error;
  }
  return response.json();
}

function setupObservations(find, endpoint, refresh) {
  const dialog = find('scObservation'), form = find('scObservationForm');
  const sales = find('scObservedSales'), stock = find('scCountedStock');
  const save = find('scSaveObservation'), clear = find('scClearObservation');
  const reload = find('scReloadObservation'), cancel = find('scCancelObservation');
  const message = find('scObservationMessage');
  let product, point, saving = false;

  function canSave() {
    if (sales.value === '' && stock.value === '') return false;
    return reading(sales) !== (point.observedSales ?? null) || reading(stock) !== (point.observedClosingStock ?? null);
  }
  function reading(input) {
    return input.value === '' ? null : input.valueAsNumber;
  }
  async function refreshAndFocus() {
    dialog.close();
    await refresh();
    find('scProducts').querySelector('.sc-edit[data-pnk="' + CSS.escape(product.pnk) + '"]')?.focus();
  }
  async function update(remove) {
    if (saving || !reload.hidden) return;
    if (!remove && (!form.reportValidity() || !canSave())) return;
    if (remove && !window.confirm('Ștergi valorile reale introduse pentru acest produs și această lună?')) return;
    saving = true;
    save.disabled = clear.disabled = cancel.disabled = true;
    sales.readOnly = stock.readOnly = true;
    message.removeAttribute('data-error');
    message.textContent = 'Se salvează…';
    try {
      await request(endpoint() + '/observations', {
        method: 'PUT', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({pnk: product.pnk, month: point.month, revision: point.observationRevision ?? 0,
          observedSales: remove ? null : reading(sales), observedClosingStock: remove ? null : reading(stock)})
      });
      await refreshAndFocus();
    } catch (error) {
      message.setAttribute('data-error', '');
      message.textContent = error.message;
      if (error.status === 409) reload.hidden = false;
    } finally {
      saving = false;
      clear.disabled = !reload.hidden;
      save.disabled = !reload.hidden || !canSave();
      cancel.disabled = false;
      sales.readOnly = stock.readOnly = !reload.hidden;
    }
  }
  form.addEventListener('submit', event => { event.preventDefault(); update(false); });
  form.addEventListener('input', () => { save.disabled = !canSave(); });
  cancel.addEventListener('click', () => dialog.close());
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  clear.addEventListener('click', () => update(true));
  reload.addEventListener('click', refreshAndFocus);
  return (selectedProduct, selectedPoint, asOf) => {
    product = selectedProduct;
    point = selectedPoint;
    find('scObservationContext').textContent = [product.name, product.pnk, monthLabel(point.month)].filter(Boolean).join(' · ');
    const currentMonth = point.month === asOf.slice(0, 7);
    sales.value = point.observedSales ?? '';
    stock.value = point.observedClosingStock ?? '';
    stock.disabled = !canEnterClosingStock(point.month, asOf);
    find('scSalesLabel').textContent = currentMonth
      ? 'Vânzări finalizate verificate până azi (buc.)' : 'Vânzări finalizate verificate în lună (buc.)';
    find('scSalesHelp').textContent = 'Din comenzi finalizate în aplicație · ' + units(point.actualSales) +
      '. O valoare verificată devine baza calculului.';
    find('scStockHelp').textContent = stock.disabled ? 'Inventarul de închidere se poate introduce în ultima zi a lunii.'
      : 'Inventarul de închidere devine baza de stoc pentru luna următoare.';
    const author = find('scObservationAuthor');
    author.textContent = '';
    if (point.observedBy && point.observedAt) {
      const stamp = new Date(point.observedAt);
      const when = Number.isFinite(stamp.getTime()) ? stamp.toLocaleString('ro-RO', {timeZone: 'Europe/Bucharest'}) : '';
      author.textContent = 'Ultima modificare · ' + [point.observedBy, when].filter(Boolean).join(' · ');
    }
    message.textContent = '';
    message.removeAttribute('data-error');
    clear.hidden = point.observedSales == null && point.observedClosingStock == null;
    reload.hidden = true;
    sales.readOnly = stock.readOnly = false;
    clear.disabled = cancel.disabled = false;
    save.disabled = true;
    dialog.showModal();
    sales.focus();
  };
}

function main() {
  const find = id => document.getElementById(id);
  const group = find('scGroup'), category = find('scCategory'), month = find('scMonth');
  const prev = find('scPrevious'), next = find('scNext'), retry = find('scRetry');
  const reportElement = find('scReport'), notice = find('scNotice');
  const query = new URLSearchParams(location.search);
  let entries = [], report = null, displayedMonth = '', controller;
  const endpoint = () => API + '/' + encodeURIComponent(group.value) + '/categories/' + encodeURIComponent(category.value);
  const edit = setupObservations(find, endpoint, async () => {
    await loadReport(month.value);
  });

  function setPeriodEnabled(enabled) {
    month.disabled = !enabled;
    prev.disabled = !enabled || month.value <= month.min;
    next.disabled = !enabled || month.value >= month.max;
  }

  function showNotice(message, retryAction) {
    notice.textContent = message;
    notice.toggleAttribute('data-error', Boolean(retryAction));
    retry.hidden = !retryAction;
    retry.onclick = retryAction || null;
  }

  function render(selected) {
    const stats = report.months.find(item => item.month === selected);
    displayedMonth = selected;
    month.value = selected;
    setPeriodEnabled(true);
    const url = new URL(location.href);
    url.searchParams.set('group', group.value);
    url.searchParams.set('category', category.value);
    url.searchParams.set('month', selected);
    history.replaceState(null, '', url);
    find('scHeading').textContent = report.title + ' · ' + monthLabel(selected);
    const rows = report.products.map(product => ({product, point: product.months.find(p => p.month === selected)}));
    const actual = totalFor(rows, 'actualSales');
    const incomplete = rows.filter(({point}) => point?.stockEom == null).length;
    const monthNow = report.asOf.slice(0, 7);
    const timing = selected === monthNow ? 'Până la ' + formatDay.format(new Date(report.asOf + 'T00:00:00Z'))
      : selected > monthNow ? 'Lună viitoare' : 'Lună încheiată';
    find('scMetrics').replaceChildren(
      metric('Vânzări proprii finalizate', actual, timing),
      metric('Volumul pieței', stats?.marketUnits, 'Raport de categorie'),
      metric('Stoc la sfârșitul lunii', totalFor(rows, 'stockEom'),
        incomplete ? 'Stoc necunoscut pentru ' + incomplete + (incomplete === 1 ? ' produs' : ' produse') : 'Total produse')
    );
    const coverage = find('scCoverage');
    coverage.hidden = selected > monthNow || (report.coverageStart != null && selected + '-01' >= report.coverageStart);
    if (!coverage.hidden) {
      coverage.textContent = report.coverageStart
        ? 'Istoricul comenzilor începe la ' + new Intl.DateTimeFormat('ro-RO', {timeZone: 'UTC'})
          .format(new Date(report.coverageStart + 'T00:00:00Z')) + '.'
        : 'Istoricul comenzilor pentru acest grup nu este disponibil.';
    }
    const editObservation = selected > monthNow ? null : (product, point) => edit(product, point, report.asOf);
    find('scProducts').replaceChildren(rows.length ? productTable(rows, editObservation)
      : element('p', 'Categoria nu conține produse pentru grupul ales.', 'sc-empty'));
    reportElement.hidden = false;
    showNotice('');
  }

  async function loadReport(preferredMonth, sameCategory = false) {
    controller?.abort();
    const current = new AbortController();
    controller = current;
    retry.hidden = true;
    reportElement.hidden = true;
    setPeriodEnabled(false);
    showNotice('Se încarcă stocurile…');
    try {
      const path = endpoint();
      if (!sameCategory) {
        const data = await request(path, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
        month.min = report.firstMonth;
        month.max = report.lastMonth;
      }
      if (current.signal.aborted) return;
      const desired = MONTH.test(preferredMonth || '') ? preferredMonth : report.asOf.slice(0, 7);
      const selected = desired < month.min ? month.min : desired > month.max ? month.max : desired;
      if (!report.months.some(item => item.month === selected)) {
        const params = new URLSearchParams({from: selected, to: selected});
        const data = await request(path + '?' + params, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
      }
      render(selected);
    } catch (error) {
      if (!current.signal.aborted) showNotice(error.message, () => loadReport(preferredMonth));
    }
  }

  function showGroup(preferredCategory, preferredMonth) {
    const choices = entries.filter(entry => entry.group === group.value).sort((a, b) => a.position - b.position);
    category.replaceChildren(...choices.map(entry => new Option(entry.title, entry.id)));
    if (choices.some(entry => String(entry.id) === preferredCategory)) category.value = preferredCategory;
    category.disabled = !choices.length;
    return loadReport(preferredMonth);
  }

  async function init() {
    showNotice('Se încarcă lista de categorii…');
    try {
      entries = await request(API + '/categories');
      if (!entries.length) {
        showNotice('Nu există încă foi de categorie încărcate.');
        return;
      }
      const groups = [...new Set(entries.map(entry => entry.group))];
      group.replaceChildren(...groups.map(code => new Option(GROUP_NAMES[code] || code, code)));
      group.value = groups.includes(query.get('group')) ? query.get('group')
        : groups.includes('S') ? 'S' : groups[0];
      group.disabled = false;
      await showGroup(query.get('category'), query.get('month'));
    } catch (error) {
      showNotice(error.message, init);
    }
  }
  group.addEventListener('change', () => showGroup(null, month.value));
  category.addEventListener('change', () => loadReport(month.value));
  month.addEventListener('change', () => {
    if (MONTH.test(month.value) && month.reportValidity()) loadReport(month.value, true);
    else month.value = displayedMonth;
  });
  prev.addEventListener('click', () => loadReport(shiftMonth(displayedMonth, -1), true));
  next.addEventListener('click', () => loadReport(shiftMonth(displayedMonth, 1), true));
  init();
}

if (typeof document !== 'undefined' && document.getElementById('stockCategories')) main();
