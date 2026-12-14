import {GROUP_NAMES} from './stock-groups.js';
import {pageLink} from './importuri.js';
import {appendForecastConfidence, forecastConfidence, forecastDetails} from './stock-forecast.js';

const API = '/app/stocuri';
const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;
const LOW_STOCK_DAYS = 30;
const formatUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 2});
const formatWholeUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 0, signDisplay: 'negative'});
const formatQuantityInput = new Intl.NumberFormat('en', {maximumFractionDigits: 0, useGrouping: false, signDisplay: 'negative'});
const formatShare = new Intl.NumberFormat('ro-RO', {style: 'percent', maximumFractionDigits: 2});
const formatMonth = new Intl.DateTimeFormat('ro-RO', {month: 'long', year: 'numeric', timeZone: 'UTC'});

export function shiftMonth(month, offset) {
  const date = new Date(month + '-01T00:00:00Z');
  date.setUTCMonth(date.getUTCMonth() + offset);
  return date.toISOString().slice(0, 7);
}

export function usedSales(point) {
  if (point && 'usedMonthlySales' in point) return point.usedMonthlySales;
  if (point?.salesBasis === 'observed') return point.effectiveSales;
  if (point?.salesBasis === 'finalized') return point.actualSales;
  return point?.projectedSales ?? null;
}

export function stockState(balance, monthlySales, month) {
  if (balance == null) return 'unknown';
  if (balance < 0) return 'deficit';
  if (balance === 0) return 'depleted';
  if (monthlySales > 0) {
    const [year, monthNumber] = month.split('-').map(Number);
    const daysInMonth = new Date(Date.UTC(year, monthNumber, 0)).getUTCDate();
    if (balance * daysInMonth <= monthlySales * LOW_STOCK_DAYS) return 'low';
  }
  return 'available';
}

// Only complete totals represent a category: an unknown stock balance is different from zero.
export function totalFor(rows, key) {
  const values = rows.map(({point}) => key === 'usedSales' ? usedSales(point) : point?.[key]);
  if (!values.length || values.some(value => value == null)) return null;
  return values.reduce((total, value) => total + Number(value), 0);
}

function units(value) {
  return value == null ? '—' : formatUnits.format(value);
}

function wholeUnits(value) {
  return value == null ? '—' : formatWholeUnits.format(value);
}

function salesUnits(value) {
  return value == null ? '—' : wholeUnits(value) + ' buc.';
}

function signedUnits(value) {
  return value > 0 ? '+' + units(value) : units(value);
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

function worksheetImport(point) {
  return point?.baseImports ?? point?.plannedImports ?? point?.sheetImports;
}

function hasImport(point) {
  return worksheetImport(point) > 0 || Boolean(point?.shipments?.length);
}

function receipt(cell, product, point, current, group, actions) {
  const shipments = point?.shipments ?? [];
  const canRestoreQuantity = Boolean(product.pnk) && point?.plannedImports != null;
  if (point?.imports > 0) cell.dataset.import = 'true';
  if (!point?.imports && !shipments.length && !canRestoreQuantity) return;
  const details = element('details', null, 'sc-import-details');
  const base = worksheetImport(point);
  const caption = point.imports ? 'Import ' + units(point.imports) + ' buc.' : 'Import';
  const summary = element('summary', caption, 'sc-receipt');
  summary.title = 'Deschide detaliile importului.';
  details.append(summary);
  function addAction(label, className, edit) {
    const button = element('button', label, className);
    button.type = 'button';
    button.setAttribute('aria-haspopup', 'dialog');
    button.addEventListener('click', () => edit(product, point));
    details.append(button);
  }
  if ((product.pnk && base) || canRestoreQuantity) {
    const label = base ? 'Modifică importul · ' + units(base) + ' buc.' : 'Modifică importul';
    addAction(label, 'sc-receipt-base', actions.base);
  } else if (base) {
    details.append(element('small', (point.plannedImports != null ? 'Import ajustat' : 'Import din foaie') + ' · ' + units(base) + ' buc.'));
  }
  for (const shipment of shipments) {
    const quantity = shipment.quantity ? ' · ' + units(shipment.quantity) + ' buc.' : '';
    const link = element('a', 'Modifică importul ' + shipment.title + quantity);
    link.href = pageLink(group, shipment.id, product.pnk);
    details.append(link);
  }
  if (product.pnk && (hasImport(point) || canPlan(point, current))) {
    if (hasImport(point)) addAction('Șterge import', 'sc-receipt-delete', actions.remove);
    else addAction('Adaugă import', 'sc-receipt-add', actions.shipment);
  }
  cell.append(details);
}

function closing(cell, balance, sales, month, valueElement) {
  const state = stockState(balance == null ? null : Number(balance), sales, month);
  cell.dataset.stockState = state;
  cell.append(valueElement ?? element('strong', wholeUnits(balance), 'sc-stock-value'));
  const label = {unknown: 'Stoc necunoscut', depleted: 'Stoc epuizat', low: 'Stoc redus'}[state];
  if (label) {
    const note = element('small', label, 'sc-stock-note');
    if (state === 'low') note.title = 'Acoperă cel mult ' + LOW_STOCK_DAYS + ' de zile la ritmul vânzărilor din lună.';
    cell.append(note);
  }
}

function stockSalesDetails(point, month, current) {
  const details = [];
  if (month <= current) details.push('Vânzări finalizate eMAG · ' + salesUnits(point?.actualSales));
  if (month >= current) {
    const estimate = usedSales(point);
    details.push('Vânzări estimate · ' + salesUnits(estimate) + (point?.forecastOverride != null ? ' (manual)' : ''));
    if (point?.fixedMonthlySales == null && point?.baseMonthlySales != null && point.baseMonthlySales !== estimate) {
      details.push('Estimare înainte de ajustare · ' + salesUnits(point.baseMonthlySales));
    }
    if (point?.forecastFormula) {
      const {sales, multiplier, divisor, minimum} = point.forecastFormula;
      const calculation = units(sales) + ' × ' + units(multiplier) + ' / ' + units(divisor);
      details.push('Calcul automat · ' + (minimum == null ? calculation : 'max(' + calculation + ', ' + units(minimum) + ')'));
    }
  } else if (point?.observedSales != null && point.effectiveSales !== point.actualSales) {
    details.push('Vânzări verificate · ' + salesUnits(point.effectiveSales));
  }
  if (point?.fixedMonthlySales != null && (month < current || point.fixedMonthlySales !== usedSales(point))) {
    details.push('Total lunar fix · ' + salesUnits(point.fixedMonthlySales));
  }
  if (point?.salesAdjustment) {
    details.push('Ajustare vânzări · ' + signedUnits(point.salesAdjustment) + ' buc.');
    if (month < current || point.forecastOverride != null) {
      details.push('Vânzări corectate · ' + salesUnits(salesCorrectionPreview(point, 'adjust', 0)));
    }
  }
  details.push(...forecastDetails({forecast: point?.forecast, prudent: point?.prudentStockEom,
    optimistic: point?.optimisticStockEom, imports: point?.imports, withdrawals: point?.withdrawals}));
  return details.join('\n');
}

function productCell(row, product, month, point, current, group, actions) {
  const cell = row.insertCell();
  cell.dataset.metric = 'stockEom';
  cell.dataset.month = month;
  if (product.pnk) cell.dataset.pnk = product.pnk;
  const balance = point?.stockEom;
  const quantity = wholeUnits(point?.stockEomExact ?? balance);
  const canEdit = product.pnk && point;
  const value = element(canEdit ? 'button' : 'strong', quantity, 'sc-stock-value');
  const details = stockSalesDetails(point, month, current);
  if (canEdit) {
    value.type = 'button';
    value.setAttribute('aria-haspopup', 'dialog');
    value.setAttribute('aria-controls', 'scActionsDialog');
    value.setAttribute('aria-label', 'Stoc ' + quantity + ' · ' + contextLabel(product, month));
    value.addEventListener('click', () => {
      value.focus({preventScroll: true});
      actions.open(product, point, current, details);
    });
  }
  value.title = (canEdit ? 'Stoc final · Apasă pentru opțiuni.' : 'Stoc final') + '\n' + details;
  value.setAttribute('aria-description', details);
  closing(cell, balance, usedSales(point), month, value);
  appendForecastConfidence(cell, point?.forecast);
  if (point?.closingAdjustment) cell.append(element('small', 'Stoc ajustat'));
  receipt(cell, product, point, current, group, actions);
}

function worksheet(report, months, actions) {
  const table = element('table', null, 'sc-summary');
  table.append(element('caption', report.title + ' · stoc la sfârșitul lunii și importuri în bucăți', 'sc-accessible'));
  const current = report.asOf.slice(0, 7);
  const products = report.products.map(product => ({product, points: new Map(product.months.map(p => [p.month, p]))}));
  const monthRow = table.createTHead().insertRow();
  const productHeading = element('th', 'Produs', 'sc-sticky');
  productHeading.scope = 'col';
  monthRow.append(productHeading);

  const totals = table.createTBody();
  totals.className = 'sc-totals';
  totals.id = 'scMonthlyTotals';
  function totalRow(label, hint) {
    const row = totals.insertRow();
    const heading = element('th', label, 'sc-sticky');
    heading.scope = 'row';
    if (hint) heading.title = hint;
    row.append(heading);
    return row;
  }
  const market = totalRow('Piață', 'Volumul categoriei din „' + report.group + '. Stocuri”, rândul 3 (Tot. cat. sales/month).');
  const share = totalRow('Cota noastră de piață', 'Vânzări finalizate / piața lunii. ≈ indică estimarea din foaia de stocuri.');
  const stock = totalRow('Stoc total');
  for (const month of months) {
    const rows = products.map(({points}) => ({point: points.get(month.month)}));
    const th = element('th', monthLabel(month.month));
    th.dataset.month = month.month;
    th.scope = 'col';
    const incoming = totalFor(rows, 'imports');
    if (incoming) {
      const quantity = element('small', signedUnits(incoming) + ' buc.');
      quantity.title = 'Importuri în lună';
      th.append(quantity);
    }
    monthRow.append(th);

    function totalCell(row, metric) {
      const cell = row.insertCell();
      cell.dataset.month = month.month;
      cell.dataset.metric = metric;
      return cell;
    }
    totalCell(market, 'marketUnits').textContent = units(month.marketUnits);
    const shareCell = totalCell(share, 'marketShare');
    const demand = totalFor(rows, 'usedSales');
    shareCell.textContent = '—';
    if (month.month > current) {
      if (month.sheetMarketShare != null) {
        shareCell.textContent = '≈ ' + formatShare.format(month.sheetMarketShare);
        shareCell.title = 'Estimare din foaia de stocuri · Marketshare';
      }
    } else if (report.coverageStart && report.coverageStart <= month.month + '-01' && month.marketUnits > 0) {
      const actual = totalFor(rows, 'actualSales');
      if (actual != null) {
        shareCell.textContent = formatShare.format(actual / month.marketUnits);
        shareCell.title = units(actual) + ' buc. finalizate / ' + units(month.marketUnits) + ' buc. în piață';
      }
    }
    const totalStock = 'stockTotalExact' in month ? month.stockTotalExact : totalFor(rows, 'stockEom');
    closing(totalCell(stock, 'stockEom'), totalStock, demand, month.month);
  }
  const body = table.createTBody();
  for (const {product, points} of products) {
    const row = body.insertRow();
    const name = element('th', product.name || product.pnk, 'sc-sticky');
    name.scope = 'row';
    if (product.pnk && product.name && product.pnk !== product.name) name.append(element('small', product.pnk));
    if (product.withdrawn) name.append(element('small', 'Produs retras', 'sc-retired'));
    row.append(name);
    for (const {month} of months) productCell(row, product, month, points.get(month), current, report.group, actions);
  }
  const wrapper = element('div', null, 'sc-table-wrap');
  wrapper.tabIndex = 0;
  wrapper.setAttribute('role', 'region');
  wrapper.setAttribute('aria-label', 'Tabel lunar pentru ' + report.title);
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

function reading(input) {
  return input.value === '' ? null : input.valueAsNumber;
}

// Editors share the product/month revision so concurrent changes survive a stale form.
function setupEditor({dialog, form, inputs, save, reset, cancel, reload, message, endpoint,
                      render, values, changed, resetPrompt, refresh, checkUnconfirmed = false, canReopen}) {
  let point, product, saving = false;
  function enableForm() {
    const locked = saving || !reload.hidden;
    for (const input of inputs) {
      if (input.tagName === 'SELECT') input.disabled = locked;
      else input.readOnly = locked;
    }
    save.disabled = locked || !changed(point);
    reset.disabled = locked;
    cancel.disabled = saving;
  }
  async function closeAndRefresh(reopen = false) {
    dialog.close();
    const selected = await refresh(product.pnk, point.month);
    if (reopen && selected && canReopen?.(selected.point, selected.current)) {
      open(selected.product, selected.point);
    }
  }
  async function update(restoring) {
    if (saving || !reload.hidden) return;
    if (!restoring && (!form.reportValidity() || !changed(point))) return;
    if (restoring && resetPrompt && !window.confirm(resetPrompt)) return;
    saving = true;
    enableForm();
    message.removeAttribute('data-error');
    message.textContent = 'Se salvează…';
    try {
      await request(endpoint(), {
        method: 'PUT', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({pnk: product.pnk, month: point.month, revision: point.observationRevision ?? 0,
          ...values(restoring)})
      });
      await closeAndRefresh();
    } catch (error) {
      message.setAttribute('data-error', '');
      message.textContent = error.message;
      if (error.status === 409) reload.hidden = false;
      else if (checkUnconfirmed && (!error.status || error.status >= 500 || error.status === 408)) {
        reload.hidden = false;
        message.textContent = 'Salvarea nu a fost confirmată. Reîncarcă valorile salvate pentru a verifica rezultatul.';
      }
    } finally {
      saving = false;
      enableForm();
    }
  }
  form.addEventListener('submit', event => { event.preventDefault(); update(false); });
  form.addEventListener('input', enableForm);
  cancel.addEventListener('click', () => dialog.close());
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  reset.addEventListener('click', () => update(true));
  reload.addEventListener('click', () => closeAndRefresh(true));
  function open(selectedProduct, selectedPoint) {
    product = selectedProduct;
    point = selectedPoint;
    reload.hidden = true;
    message.textContent = '';
    message.removeAttribute('data-error');
    reset.hidden = !render(product, point);
    enableForm();
    dialog.showModal();
    inputs[0].focus();
  }
  return open;
}

function contextLabel(product, month) {
  return [product.name, product.pnk, monthLabel(month)].filter(Boolean).join(' · ');
}

function hasStock(point) {
  return point.stockEom != null;
}

function canPlan(point, current) {
  return point.month >= current;
}

function setupActions(find, editors) {
  const dialog = find('scActionsDialog');
  find('scActionsCancel').addEventListener('click', () => dialog.close());
  return (product, point, current, details) => {
    find('scActionsTitle').textContent = contextLabel(product, point.month);
    find('scActionDetails').textContent = details;
    const importButton = find('scActionShipment');
    const occupied = hasImport(point);
    importButton.textContent = occupied ? 'Șterge import' : 'Adaugă import';
    const planning = canPlan(point, current);
    const actions = [
      [find('scActionClosing'), editors.closing, hasStock(point)],
      [find('scActionForecast'), editors.forecast, planning],
      [find('scActionCorrection'), editors.correction, point.month <= current],
      [importButton, occupied ? editors.remove : editors.shipment, occupied || planning]
    ];
    for (const [button, edit, available] of actions) {
      button.hidden = !available;
      button.onclick = () => {
        dialog.close();
        edit(product, point);
      };
    }
    dialog.showModal();
  };
}

function setupClosingStock(find, endpoint, refresh) {
  const qty = find('scClosingQty');
  qty.addEventListener('focus', () => qty.select());
  let expectedStock;
  return setupEditor({
    dialog: find('scClosingDialog'), form: find('scClosingForm'), inputs: [qty],
    save: find('scClosingSave'), reset: find('scClosingReset'), cancel: find('scClosingCancel'),
    reload: find('scClosingReload'), message: find('scClosingMessage'), refresh,
    endpoint: () => endpoint() + '/closing-stock', checkUnconfirmed: true, canReopen: hasStock,
    resetPrompt: 'Anulezi ajustarea stocului pentru acest produs și această lună?',
    changed: () => Number.isSafeInteger(reading(qty)) && qty.value !== expectedStock && String(reading(qty)) !== expectedStock,
    values: remove => ({expectedStock, quantity: remove ? null : reading(qty)}),
    render(product, point) {
      find('scClosingContext').textContent = contextLabel(product, point.month);
      expectedStock = point.stockEomExact ?? String(point.stockEom);
      qty.value = formatQuantityInput.format(expectedStock);
      return point.closingAdjustment != null;
    }
  });
}

function setupForecast(find, endpoint, refresh) {
  const qty = find('scForecastQty');
  const reset = find('scForecastReset');
  qty.addEventListener('focus', () => qty.select());
  return setupEditor({
    dialog: find('scForecastDialog'), form: find('scForecastForm'), inputs: [qty],
    save: find('scForecastSave'), reset, cancel: find('scForecastCancel'),
    reload: find('scForecastReload'), message: find('scForecastMessage'), refresh,
    endpoint: () => endpoint() + '/sales-forecast', checkUnconfirmed: true, canReopen: canPlan,
    changed(point) {
      const value = reading(qty);
      return Number.isSafeInteger(value) && value >= 0 && value !== point.forecastOverride;
    },
    values: remove => ({quantity: remove ? null : reading(qty)}),
    render(product, point) {
      find('scForecastContext').textContent = contextLabel(product, point.month);
      const estimate = usedSales(point);
      qty.value = estimate == null ? '' : formatQuantityInput.format(estimate);
      reset.textContent = point.fixedMonthlySales != null || point.salesAdjustment
        ? 'Revino la vânzările ajustate' : 'Revino la estimarea automată';
      return point.forecastOverride != null;
    }
  });
}

export function salesCorrectionPreview(point, operation, quantity) {
  if (!Number.isSafeInteger(quantity)) return null;
  if (operation === 'set') return quantity < 0 ? null : quantity;
  const base = 'baseMonthlySales' in point ? point.baseMonthlySales : usedSales(point);
  if (base == null) return null;
  const result = base + (point.salesAdjustment ?? 0) + quantity;
  if (point.fixedMonthlySales != null && result < 0) return null;
  return Math.max(0, result);
}

function setupCorrections(find, endpoint, refresh) {
  const operation = find('scCorrectionOperation'), qty = find('scCorrectionQty');
  const label = find('scCorrectionLabel'), help = find('scCorrectionHelp');
  const preview = find('scCorrectionPreview');
  let point;

  function updatePreview() {
    const quantity = reading(qty);
    preview.textContent = '';
    if (!Number.isSafeInteger(quantity)) return;
    const result = salesCorrectionPreview(point, operation.value, quantity);
    if (result != null) {
      preview.textContent = 'Vânzări după ajustare · ' + wholeUnits(result) + ' buc.';
    } else if (point.fixedMonthlySales != null || operation.value === 'set') {
      preview.textContent = 'Totalul vândut trebuie să fie cel puțin zero.';
    } else {
      preview.textContent = 'Totalul va fi disponibil când există o bază de calcul.';
    }
  }

  function showOperation() {
    const setTotal = operation.value === 'set';
    qty.value = '';
    if (setTotal) qty.min = '0';
    else qty.removeAttribute('min');
    label.textContent = setTotal ? 'Total vândut în lună (buc.)' : 'Ajustare nouă a vânzărilor (± buc.)';
    help.textContent = setTotal
      ? 'Totalul introdus înlocuiește vânzările folosite pentru această lună și ajustările lor.'
      : 'Introdu doar diferența de adăugat sau de scăzut din totalul lunii.';
    if (point.forecastOverride != null) help.textContent += ' Stocul folosește estimarea manuală cât timp este activă.';
    preview.textContent = '';
  }

  operation.addEventListener('input', showOperation);
  qty.addEventListener('input', updatePreview);
  return setupEditor({
    dialog: find('scCorrectionDialog'), form: find('scCorrectionForm'), inputs: [qty, operation],
    save: find('scCorrectionSave'), reset: find('scCorrectionReset'), cancel: find('scCorrectionCancel'), checkUnconfirmed: true,
    reload: find('scCorrectionReload'), message: find('scCorrectionMessage'), refresh,
    endpoint: () => endpoint() + '/sales-correction',
    resetPrompt: 'Ștergi toate corectările de vânzări pentru acest produs și această lună?',
    changed() {
      const value = reading(qty);
      if (!Number.isSafeInteger(value)) return false;
      if (operation.value === 'set') return value >= 0 && (value !== point.fixedMonthlySales || Boolean(point.salesAdjustment));
      return value !== 0 && (point.fixedMonthlySales == null || salesCorrectionPreview(point, 'adjust', value) != null);
    },
    values: remove => ({operation: remove ? 'clear' : operation.value, quantity: remove ? null : reading(qty)}),
    render(product, selectedPoint) {
      point = selectedPoint;
      find('scCorrectionContext').textContent = contextLabel(product, point.month);
      operation.value = 'set';
      showOperation();
      return point.fixedMonthlySales != null || Boolean(point.salesAdjustment) || point.observedSales != null;
    }
  });
}

function setupBase(find, endpoint, refresh) {
  const qty = find('scImportQty');
  return setupEditor({
    dialog: find('scImportDialog'), form: find('scImportForm'), inputs: [qty],
    save: find('scImportSave'), reset: find('scImportReset'), cancel: find('scImportCancel'),
    reload: find('scImportReload'), message: find('scImportMessage'),
    endpoint: () => endpoint() + '/planned-imports', refresh,
    changed: point => qty.value !== '' && Number.isSafeInteger(reading(qty)) && reading(qty) >= 0 &&
      reading(qty) !== point.plannedImports,
    values: remove => ({plannedImports: remove ? null : reading(qty)}),
    render(product, point) {
      find('scImportContext').textContent = contextLabel(product, point.month);
      qty.value = point.baseImports ?? point.plannedImports ?? point.sheetImports ?? '';
      find('scImportSource').textContent = 'Cantitate din foaie · ' + units(point.sheetImports) + ' buc.';
      return point.plannedImports != null;
    }
  });
}

function shipmentStorageKey(path, product, point) {
  return path + '?' + new URLSearchParams({pnk: product.pnk, month: point.month});
}

function setupShipment(find, endpoint, getGroup, refresh) {
  const dialog = find('scShipmentDialog'), form = find('scShipmentForm');
  const dossier = find('scShipmentDossier'), qty = find('scShipmentQty'), reference = find('scShipmentReference');
  const save = find('scShipmentSave'), cancel = find('scShipmentCancel'), reload = find('scShipmentReload');
  const message = find('scShipmentMessage');
  let product, point, path, storageKey, pending, suggestion, choices, opening = 0, saving = false;

  function selectedDossier() {
    return choices.find(item => item.id === dossier.value);
  }

  function updateForm() {
    const locked = saving || pending != null || !reload.hidden;
    dossier.disabled = locked || (!choices.length && !dossier.value);
    const creating = dossier.value === 'new';
    reference.hidden = find('scShipmentRefLabel').hidden = !creating;
    reference.readOnly = locked;
    const adopted = selectedDossier()?.existingQuantity != null;
    qty.readOnly = locked || adopted || !dossier.value;
    save.disabled = saving || !reload.hidden || (!pending && (!dossier.value ||
      (!adopted && (!Number.isSafeInteger(reading(qty)) || reading(qty) < 1))));
    cancel.disabled = saving;
  }

  function showChoices(items) {
    choices = items;
    dossier.replaceChildren();
    if (choices.length) dossier.append(new Option('Alege dosarul', ''));
    for (const [createdToday, label] of [[true, 'Create azi'], [false, 'Alte importuri']]) {
      const group = element('optgroup');
      group.label = label;
      for (const item of choices.filter(choice => choice.createdToday === createdToday)) {
        const name = ['Import ' + item.reference, item.title].filter(Boolean).join(' · ');
        group.append(new Option(name, item.id));
      }
      if (group.children.length) dossier.append(group);
    }
    dossier.append(new Option('Import nou', 'new'));
    updateForm();
  }

  dossier.addEventListener('change', () => {
    const selected = selectedDossier();
    qty.value = selected?.existingQuantity ?? '';
    message.textContent = selected?.existingQuantity != null ? 'Cantitatea este deja în dosar.' : '';
    updateForm();
  });
  form.addEventListener('input', updateForm);
  cancel.addEventListener('click', () => dialog.close());
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  reload.addEventListener('click', async () => {
    dialog.close();
    const selected = await refresh(product.pnk, point.month);
    if (selected && canPlan(selected.point, selected.current) && !hasImport(selected.point)) open(selected.product, selected.point);
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (saving || save.disabled || !form.reportValidity()) return;
    saving = true;
    message.removeAttribute('data-error');
    message.textContent = 'Se salvează…';
    updateForm();
    try {
      if (!pending) {
        const target = selectedDossier();
        pending = {pnk: product.pnk, month: point.month, requestId: crypto.randomUUID(),
          quantity: target?.existingQuantity != null ? null : reading(qty)};
        if (target) {
          pending.importId = target.id;
          pending.revision = target.revision;
        } else {
          const custom = reference.value.trim();
          if (custom && custom !== suggestion) pending.reference = custom;
        }
        sessionStorage.setItem(storageKey, JSON.stringify(pending));
      }
      const saved = await request(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(pending)});
      const attached = Boolean(pending.importId);
      sessionStorage.removeItem(storageKey);
      pending = null;
      dialog.close();
      const link = element('a', 'Deschide dosarul');
      link.href = pageLink(getGroup(), saved.id, attached ? product.pnk : null);
      const confirmation = 'Import ' + saved.reference + (attached ? ' asociat' : ' creat');
      find('scShipmentConfirmation').replaceChildren(confirmation + ' · ', link);
      await refresh(product.pnk, point.month);
    } catch (error) {
      if (error.status >= 400 && error.status < 500 && error.status !== 408) {
        sessionStorage.removeItem(storageKey);
        pending = null;
        reload.hidden = ![404, 409, 410].includes(error.status);
      }
      message.setAttribute('data-error', '');
      message.textContent = pending
        ? 'Salvarea nu a fost confirmată. Apasă din nou „Salvează” pentru același transport.'
        : error.message;
    } finally {
      saving = false;
      updateForm();
    }
  });

  async function open(selectedProduct, selectedPoint) {
    const currentOpening = ++opening;
    product = selectedProduct;
    point = selectedPoint;
    path = endpoint() + '/shipments';
    storageKey = shipmentStorageKey(path, product, point);
    pending = JSON.parse(sessionStorage.getItem(storageKey));
    choices = [];
    suggestion = '';
    reload.hidden = true;
    qty.value = pending?.quantity ?? '';
    reference.value = pending?.reference ?? '';
    find('scShipmentContext').textContent = contextLabel(product, point.month);
    message.removeAttribute('data-error');
    message.textContent = pending ? 'Salvarea anterioară nu a fost confirmată. Apasă „Salvează” pentru a o verifica.' : '';
    dossier.replaceChildren(pending
      ? new Option(pending.importId ? 'Dosar selectat anterior' : 'Import nou', pending.importId || 'new')
      : new Option('Se încarcă…', ''));
    updateForm();
    dialog.showModal();
    if (pending) {
      save.focus();
      return;
    }
    const active = () => opening === currentOpening && dialog.open;
    request(API + '/' + encodeURIComponent(getGroup()) + '/imports/next-reference').then(next => {
      if (active() && !reference.value && !saving && !pending) {
        suggestion = next.reference;
        reference.value = suggestion;
      }
    }).catch(() => { /* The server can allocate the number at save time. */ });
    try {
      const params = new URLSearchParams({pnk: product.pnk, month: point.month});
      const items = await request(path + '/options?' + params);
      if (active()) {
        showChoices(items);
        (choices.length ? dossier : qty).focus();
      }
    } catch (error) {
      if (active()) {
        dossier.replaceChildren(new Option('Dosare indisponibile', ''));
        message.textContent = error.message;
        message.setAttribute('data-error', '');
        reload.hidden = false;
        updateForm();
      }
    }
  }
  return open;
}

function setupShipmentRemoval(find, endpoint, getGroup, refresh) {
  const dialog = find('scDeleteDialog'), form = find('scDeleteForm');
  const source = find('scDeleteSource'), help = find('scDeleteHelp'), message = find('scDeleteMessage');
  const save = find('scDeleteSave'), cancel = find('scDeleteCancel'), reload = find('scDeleteReload');
  let product, point, saving = false;
  function describe() {
    save.disabled = !source.value;
    if (!source.value) {
      help.textContent = '';
      return;
    }
    help.textContent = source.value === 'sheet'
      ? 'Cantitatea din foaie va fi scoasă din stocul lunii. O poți restabili din „Import”.'
      : 'Se scoate produsul din dosar. Dacă este singurul produs, dosarul trece în „Importuri șterse”.';
  }
  source.addEventListener('change', describe);
  cancel.addEventListener('click', () => dialog.close());
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  reload.addEventListener('click', async () => {
    dialog.close();
    const selected = await refresh(product.pnk, point.month);
    if (selected && hasImport(selected.point)) open(selected.product, selected.point);
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (saving || save.disabled || !source.value) return;
    const path = endpoint();
    const body = {pnk: product.pnk, month: point.month};
    const sheet = source.value === 'sheet';
    const target = point.shipments?.find(item => item.id === source.value);
    if (sheet) {
      body.revision = point.observationRevision ?? 0;
      body.plannedImports = 0;
    } else {
      body.importId = target.id;
      body.revision = target.revision;
    }
    saving = source.disabled = save.disabled = cancel.disabled = true;
    message.textContent = 'Se șterge…';
    message.removeAttribute('data-error');
    try {
      await request(path + (sheet ? '/planned-imports' : '/shipments/remove'), {
        method: sheet ? 'PUT' : 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)
      });
      sessionStorage.removeItem(shipmentStorageKey(path + '/shipments', product, point));
      dialog.close();
      const confirmation = find('scShipmentConfirmation');
      if (sheet) confirmation.textContent = 'Importul din foaie a fost scos din stocul lunii.';
      else {
        const link = element('a', 'Importuri șterse');
        link.href = pageLink(getGroup()) + '&view=deleted';
        confirmation.replaceChildren('Produs scos din importul ' + target.title + ' · ', link);
      }
      await refresh(product.pnk, point.month);
    } catch (error) {
      message.setAttribute('data-error', '');
      message.textContent = error.message;
      reload.hidden = false;
    } finally {
      saving = cancel.disabled = false;
      source.disabled = save.disabled = !reload.hidden;
    }
  });
  function open(selectedProduct, selectedPoint) {
    product = selectedProduct;
    point = selectedPoint;
    find('scDeleteContext').textContent = contextLabel(product, point.month);
    const options = [];
    if (worksheetImport(point) > 0) options.push(new Option('Din foaie · ' + units(worksheetImport(point)) + ' buc.', 'sheet'));
    for (const shipment of point.shipments ?? []) {
      options.push(new Option('Import ' + shipment.title + ' · ' + units(shipment.quantity) + ' buc.', shipment.id));
    }
    if (options.length > 1) options.unshift(new Option('Alege importul', ''));
    source.replaceChildren(...options);
    source.disabled = save.disabled = cancel.disabled = false;
    reload.hidden = true;
    message.textContent = '';
    message.removeAttribute('data-error');
    describe();
    dialog.showModal();
    cancel.focus();
  }
  return open;
}

export function selectPeriod(requested, report) {
  if (!MONTH.test(requested?.from) || !MONTH.test(requested?.to) || requested.from > requested.to) {
    return {from: report.from, to: report.to};
  }
  const clamp = value => value < report.firstMonth ? report.firstMonth : value > report.lastMonth ? report.lastMonth : value;
  return {from: clamp(requested.from), to: clamp(requested.to)};
}

function main() {
  const find = id => document.getElementById(id);
  const group = find('scGroup'), category = find('scCategory'), retry = find('scRetry');
  const fromInput = find('scFrom'), toInput = find('scTo');
  const reportElement = find('scReport'), notice = find('scNotice');
  const query = new URLSearchParams(location.search);
  let preferredPeriod = {from: query.get('from'), to: query.get('to')};
  const legacyMonth = query.get('month');
  if (!preferredPeriod.from && !preferredPeriod.to && MONTH.test(legacyMonth)) {
    preferredPeriod = {from: legacyMonth, to: shiftMonth(legacyMonth, 6)};
  }
  let entries = [], report = null, displayedPeriod, controller;
  const endpoint = () => API + '/' + encodeURIComponent(group.value) + '/categories/' + encodeURIComponent(category.value);
  async function refreshEditor(pnk, selectedMonth, showImports = false) {
    const scroll = find('scProducts').querySelector('.sc-table-wrap');
    const left = scroll?.scrollLeft || 0, top = scroll?.scrollTop || 0;
    if (!await loadReport(displayedPeriod, true, true)) return;
    const grid = find('scProducts').querySelector('.sc-table-wrap');
    grid?.scrollTo(left, top);
    const cell = grid?.querySelector('td[data-pnk="' + CSS.escape(pnk) + '"][data-month="' + selectedMonth + '"]');
    const receipt = showImports ? cell?.querySelector('.sc-import-details') : null;
    if (receipt) receipt.open = true;
    const trigger = receipt?.querySelector('summary') ?? cell?.querySelector('button.sc-stock-value');
    trigger?.focus({preventScroll: true});
    const product = report.products.find(item => item.pnk === pnk);
    const point = product?.months.find(item => item.month === selectedMonth);
    if (point && cell) return {product, point, current: report.asOf.slice(0, 7)};
  }
  const refreshImports = (pnk, month) => refreshEditor(pnk, month, true);
  const base = setupBase(find, endpoint, refreshImports);
  const shipment = setupShipment(find, endpoint, () => group.value, refreshImports);
  const remove = setupShipmentRemoval(find, endpoint, () => group.value, refreshImports);
  const open = setupActions(find, {
    closing: setupClosingStock(find, endpoint, refreshEditor),
    forecast: setupForecast(find, endpoint, refreshEditor),
    correction: setupCorrections(find, endpoint, refreshEditor),
    shipment, remove
  });
  const actions = {open, base, shipment, remove};
  find('scLowStock').title = 'Cel mult ' + LOW_STOCK_DAYS + ' de zile de stoc la ritmul vânzărilor din lună.';

  function showNotice(message, retryAction) {
    notice.textContent = message;
    notice.toggleAttribute('data-error', Boolean(retryAction));
    retry.hidden = !retryAction;
    retry.onclick = retryAction || null;
  }

  function render(period) {
    displayedPeriod = period;
    const {from, to} = period;
    fromInput.value = from;
    toInput.value = to;
    fromInput.disabled = toInput.disabled = false;
    const url = new URL(location.href);
    url.searchParams.set('group', group.value);
    url.searchParams.set('category', category.value);
    url.searchParams.delete('month');
    url.searchParams.delete('view');
    url.searchParams.set('from', from);
    url.searchParams.set('to', to);
    history.replaceState(null, '', url);
    find('scHeading').textContent = report.title;
    const monthNow = report.asOf.slice(0, 7);
    const coverage = find('scCoverage');
    coverage.hidden = from > monthNow || (report.coverageStart != null && from + '-01' >= report.coverageStart);
    if (!coverage.hidden) {
      coverage.textContent = report.coverageStart
        ? 'Istoricul comenzilor începe la ' + new Intl.DateTimeFormat('ro-RO', {timeZone: 'UTC'})
          .format(new Date(report.coverageStart + 'T00:00:00Z')) + '.'
        : 'Istoricul comenzilor pentru acest grup nu este disponibil.';
    }
    const months = report.months.filter(item => item.month >= from && item.month <= to);
    find('scForecastLegend').hidden = !report.products.some(product => product.months.some(point =>
      point.month >= from && point.month <= to && forecastConfidence(point.forecast)));
    find('scProducts').replaceChildren(report.products.length ? worksheet(report, months, actions)
      : element('p', 'Categoria nu conține produse pentru grupul ales.', 'sc-empty'));
    reportElement.hidden = false;
    showNotice('');
  }

  async function loadReport(requested, sameCategory = false, force = false) {
    if (!sameCategory) find('scShipmentConfirmation').replaceChildren();
    controller?.abort();
    const current = new AbortController();
    controller = current;
    retry.hidden = true;
    reportElement.hidden = true;
    fromInput.disabled = toInput.disabled = true;
    showNotice('Se încarcă stocurile…');
    try {
      const path = endpoint();
      if (!sameCategory) {
        const data = await request(path, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
        fromInput.min = toInput.min = report.firstMonth;
        fromInput.max = toInput.max = report.lastMonth;
      }
      if (current.signal.aborted) return;
      const period = selectPeriod(requested, report);
      if (force || report.from > period.from || report.to < period.to) {
        const params = new URLSearchParams(period);
        const data = await request(path + '?' + params, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
      }
      render(period);
      return true;
    } catch (error) {
      if (!current.signal.aborted) showNotice(error.message, () => loadReport(requested));
    }
  }

  function showGroup(preferredCategory) {
    const choices = entries.filter(entry => entry.group === group.value).sort((a, b) => a.position - b.position);
    category.replaceChildren(...choices.map(entry => new Option(entry.title, entry.id)));
    if (choices.some(entry => String(entry.id) === preferredCategory)) category.value = preferredCategory;
    category.disabled = !choices.length;
    return loadReport(preferredPeriod);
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
      await showGroup(query.get('category'));
    } catch (error) {
      showNotice(error.message, init);
    }
  }
  group.addEventListener('change', () => showGroup(null));
  category.addEventListener('change', () => loadReport(preferredPeriod));
  function changePeriod(event) {
    const input = event.target;
    if (!MONTH.test(input.value) || !input.reportValidity()) {
      input.value = input === fromInput ? displayedPeriod.from : displayedPeriod.to;
      return;
    }
    if (fromInput.value > toInput.value) {
      if (input === fromInput) toInput.value = input.value;
      else fromInput.value = input.value;
    }
    preferredPeriod = {from: fromInput.value, to: toInput.value};
    loadReport(preferredPeriod, true);
  }
  fromInput.addEventListener('change', changePeriod);
  toInput.addEventListener('change', changePeriod);
  window.addEventListener('pageshow', event => {
    if (event.persisted && displayedPeriod) loadReport(displayedPeriod, true, true);
  });
  init();
}

if (typeof document !== 'undefined' && document.getElementById('stockCategories')) main();
