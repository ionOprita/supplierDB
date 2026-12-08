import {GROUP_NAMES} from './stock-groups.js';

const API = '/app/stocuri';
const METHODS = ['AIR', 'RAIL', 'SEA', 'TRUCK'];
const STATUS = ['Comandat', 'Expediat', 'In vama', 'Livrat'];
const WORKFLOW_LABELS = {incomplete: 'De completat', in_progress: 'În curs', ready: 'De finalizat', finalized: 'Finalizat'};
const confirmationTime = new Intl.DateTimeFormat('ro-RO', {dateStyle: 'medium', timeStyle: 'short'});
const arrivalMonth = new Intl.DateTimeFormat('ro-RO', {month: 'long', year: 'numeric', timeZone: 'UTC'});
const PAYMENTS = {purchase: 'Achiziție', freight: 'Transport', duty: 'Taxă vamală', vat: 'TVA'};
const CHECKS = [
  ['defects', 'Defecte raportate și soluționate'], ['manual', 'Manual sau artwork pregătit'],
  ['pallet', 'Marfă paletizată'], ['ean', 'EAN verificat'], ['freightQuote', 'Ofertă transport solicitată'],
  ['receptionDocs', 'Documente de recepție trimise'], ['eTransport', 'e-Transport'],
  ['customsDeclarations', 'Declarații vamale trimise']
];
const numberFormat = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 4});
const moneyFormat = new Intl.NumberFormat('ro-RO', {minimumFractionDigits: 2, maximumFractionDigits: 2});

export function pageLink(group, id, pnk) {
  const params = new URLSearchParams({group});
  if (id) {
    params.set('import', id);
    if (pnk && id !== 'new') params.set('pnk', pnk);
  }
  return '/private/importuri?' + params;
}

function trashLink(group) {
  return pageLink(group) + '&view=deleted';
}

export function searchRegister(rows, query, state = '') {
  const normalize = value => String(value ?? '').normalize('NFD').replace(/\p{M}/gu, '').toLocaleLowerCase('ro');
  const term = normalize(query.trim());
  return rows.filter(row => (!state || row.workflow?.state === state) &&
    [row.reference, row.title, row.sellingCompany, row.status, row.method, WORKFLOW_LABELS[row.workflow?.state],
      row.orderDate, row.eta, row.arrivalDate, row.plannedMonth, row.units, row.tracking?.number, row.tracking?.port,
      row.tracking?.etaFrom, row.tracking?.etaTo, row.tracking?.deliveredOn].some(value => normalize(value).includes(term)));
}

export function applyPacking(line, product, method) {
  const packing = product.packing?.[method];
  for (const key of ['piecesPerCarton', 'kgPerCarton', 'm3PerCarton']) {
    line[key] = packing?.[key] ?? null;
  }
}

const TRACKING_TYPES = {
  AWB: 'AWB de colet', CONTAINER: 'Container', MBL: 'Conosament principal (MBL)', BOOKING: 'Rezervare maritimă (booking)'
};
const TRACKING_STATES = {
  PENDING: 'În așteptarea sincronizării', UNCONFIGURED: 'Furnizorul nu este configurat',
  ACTIVE: 'Urmărire activă', COMPLETE: 'Urmărire încheiată',
  REVIEW: 'Verifică referința transportului', RETRY: 'Sincronizarea va fi reîncercată', ERROR: 'Sincronizarea necesită atenție'
};
const SHIPMENT_STATUSES = {
  NEW: 'Transport nou', INPROGRESS: 'Identificare în curs', BOOKED: 'Spațiu rezervat', LOADED: 'Încărcat pe navă',
  SAILING: 'În navigație', ARRIVED: 'Ajuns în port', DISCHARGED: 'Descărcat în port', UNTRACKED: 'Transport neurmărit',
  NotFound: 'Colet negăsit', InfoReceived: 'Date primite de curier', InTransit: 'În tranzit', Expired: 'Urmărire expirată',
  AvailableForPickup: 'Disponibil pentru ridicare', OutForDelivery: 'În curs de livrare', Delivered: 'Livrat de curier',
  DeliveryFailure: 'Livrare nereușită', Exception: 'Incident de transport', Exception_Returned: 'Returnat expeditorului',
  Exception_Returning: 'În curs de returnare'
};

function webUrl(value) {
  if (!/^https?:\/\//i.test(value || '')) return null;
  try { return new URL(value).href; } catch { return null; }
}

function parcelCarrier(value) {
  const match = /\b(DHL|FEDEX|FEDERAL EXPRESS|GLS|UPS)\b/i.exec(value || '');
  if (!match) return null;
  return match[1].toUpperCase().replace('FEDERAL EXPRESS', 'FEDEX');
}

function validContainer(number) {
  // ISO 6346 assigns letter values starting at 10 and skips multiples of 11.
  const values = '0123456789A BCDEFGHIJK LMNOPQRSTU VWXYZ';
  let sum = 0;
  for (let i = 0; i < 10; ++i) sum += values.indexOf(number[i]) * (2 ** i);
  return (sum % 11) % 10 === Number(number[10]);
}

export function trackingReference(fields) {
  const ref = (fields.tracking || '').trim().toUpperCase();
  const type = (fields.trackingType || '').trim().toUpperCase();
  if (!ref) return {message: 'Introdu un singur număr de urmărire.'};
  if (/^(?:H[ ./-]*B[ ./-]*L|HOUSE[ ./-]*(?:B[ ./-]*L|BILL)|(?:VESSEL|VOYAGE|VOIAJ|NAVA|NAVĂ)(?:[^A-Z]|$))/.test(ref)) {
    return {message: 'Cere expeditorului numărul containerului, conosamentul principal (MBL) sau rezervarea liniei maritime.'};
  }
  const container = /^([A-Z]{3}[UJZ])[ -]?(\d{6})[ -]?(\d)$/.exec(ref);
  if (!container && /[\s,;|+&]/.test(ref)) {
    return {message: 'Introdu o singură referință. Pentru mai multe numere, poți păstra linkul expeditorului.'};
  }
  if (type && !Object.hasOwn(TRACKING_TYPES, type)) return {message: 'Alege tipul numărului de urmărire.'};
  let number = ref;
  if (container || type === 'CONTAINER') {
    number = container?.slice(1).join('');
    if (!number || !validContainer(number)) return {message: 'Verifică cele patru litere și cele șapte cifre ale containerului, inclusiv cifra de control.'};
    if (type && type !== 'CONTAINER') return {message: 'Numărul corespunde unui container. Selectează tipul Container.'};
  }
  const carrier = parcelCarrier(fields.carrier);
  const ups = /^1Z[A-Z0-9]{16}$/.test(number);
  const kind = type || (container ? 'CONTAINER' : carrier || ups ? 'AWB' : '');
  if (!kind) return {message: 'Alege tipul numărului din documentul de transport (AWB, container, MBL sau booking).'};
  const oceanBill = kind === 'MBL' || kind === 'BOOKING';
  const token = oceanBill ? /^[A-Z0-9]+(?:[/-][A-Z0-9]+)*$/ : /^[A-Z0-9]+(?:-[A-Z0-9]+)*$/;
  if (number.length < (oceanBill ? 4 : 5) || number.length > 50 || !/[0-9]/.test(number) || !token.test(number)) {
    return {message: 'Verifică numărul de pe documentul de transport sau introdu linkul expeditorului.'};
  }
  const line = fields.trackingShippingLine?.trim().toUpperCase();
  if (kind !== 'AWB' && line && !/^(?:SG_)?[A-Z0-9]{4}$/.test(line)) {
    return {message: 'Verifică codul SCAC al liniei maritime (patru litere sau cifre, opțional cu prefixul SG_).'};
  }
  return {kind, number, carrier: kind === 'AWB' ? (ups ? 'UPS' : carrier) : null};
}

export function trackingUrl(fields, snapshot) {
  const explicit = fields.trackingLink?.trim();
  if (explicit) return webUrl(explicit);
  const ref = trackingReference(fields);
  if (!ref.kind) return null;
  const providerLink = snapshot?.kind === ref.kind && snapshot.number === ref.number && webUrl(snapshot.trackingUrl);
  if (providerLink) return providerLink;
  if (ref.kind !== 'AWB') return null;
  const urls = {
    DHL: 'https://www.dhl.com/ro-ro/home/tracking.html?tracking-id=',
    FEDEX: 'https://www.fedex.com/fedextrack/?trknbr=',
    GLS: 'https://gls-group.com/RO/en/parcel-tracking/?match=',
    UPS: 'https://www.ups.com/track?tracknum='
  };
  return (urls[ref.carrier] || 'https://t.17track.net/en#nums=') + encodeURIComponent(ref.number);
}

export function deliveryDates(arrival, transitEta, tracking, twoStop = false) {
  const dates = [];
  if (arrival) dates.push(['Data livrării', calendarDay(arrival)]);
  const sea = tracking?.provider === 'SHIPSGO';
  const parcel = tracking?.provider === '17TRACK';
  if (parcel && tracking.deliveredOn && tracking.deliveredOn !== arrival) {
    dates.push([twoStop ? 'Etapă livrată de curier' : 'Livrare raportată de curier', calendarDay(tracking.deliveredOn)]);
  }
  const from = tracking?.etaFrom;
  const to = tracking?.etaTo;
  if ((sea || parcel) && (from || to) && !arrival && !(parcel && tracking.deliveredOn)) {
    const range = from && to && from !== to ? calendarDay(from) + ' – ' + calendarDay(to) : calendarDay(from || to);
    dates.push([sea ? 'ETA în port' + (tracking.port ? ' · ' + tracking.port : '') :
      twoStop ? 'ETA etapă curier' : twoStop === null ? 'ETA curier' : 'ETA la destinatar', range]);
  }
  if (transitEta && !arrival && (sea || twoStop || !dates.length)) dates.push(['Livrare estimată prin tranzit', calendarDay(transitEta)]);
  return dates;
}

function newDocument() {
  return {id: null, revision: 0, fields: {}, lines: [], transfers: [], invoices: [], taric: []};
}

function node(tag, text, className) {
  const el = document.createElement(tag);
  if (text != null) el.textContent = text;
  if (className) el.className = className;
  return el;
}

function button(label, listener, className) {
  const el = node('button', label, className);
  el.type = 'button';
  el.addEventListener('click', listener);
  return el;
}

function metric(value, money = false) {
  if (value == null || value === '') return '—';
  return (money ? moneyFormat : numberFormat).format(Number(value));
}

function calendarDay(value) {
  if (!value) return '—';
  const match = /^(\d{4})-(\d\d)-(\d\d)$/.exec(value);
  return match ? match[3] + '.' + match[2] + '.' + match[1] : value;
}

function statusBadge(value) {
  const badge = node('span', value === 'In vama' ? 'În vamă' : value, 'imports-status');
  badge.dataset.state = {Comandat: 'ordered', Expediat: 'shipped', 'In vama': 'customs', Livrat: 'delivered'}[value] || '';
  return badge;
}

function workflowBadge(state) {
  const badge = node('span', WORKFLOW_LABELS[state] || '—', 'imports-workflow-badge');
  badge.dataset.state = state;
  return badge;
}

async function request(url, method = 'GET', payload, requestId) {
  const headers = {Accept: 'application/json'};
  if (payload) headers['Content-Type'] = 'application/json';
  if (requestId) headers['Idempotency-Key'] = requestId;
  const res = await fetch(url, {method, headers, body: payload ? JSON.stringify(payload) : undefined});
  if (!res.ok) {
    const failure = await res.json().catch(() => ({}));
    const error = new Error(failure.error || 'Cererea nu a reușit (HTTP ' + res.status + ').');
    error.status = res.status;
    throw error;
  }
  return res.json();
}

function table(headers, className) {
  const wrap = node('div', null, 'imports-table-wrap');
  const element = node('table', null, className);
  const head = element.createTHead().insertRow();
  for (const title of headers) {
    const th = node('th', title);
    th.scope = 'col';
    head.append(th);
  }
  const body = element.createTBody();
  wrap.append(element);
  return {wrap, body};
}

function main() {
  const byId = id => document.getElementById(id);
  const groupSelect = byId('importGroup');
  const notice = byId('importNotice');
  const retry = byId('importsRetry');
  const editor = byId('importEditor');
  const saveButton = byId('saveImport');
  const transitionButton = byId('transitionImport');
  const deleteButton = byId('deleteImport');
  const saveStatus = byId('importSaveStatus');
  const sections = byId('importSections');
  const costs = byId('importCosts');
  const search = byId('importSearch');
  const filter = byId('importWorkflowFilter');
  const params = new URLSearchParams(location.search);
  const requestedGroup = params.get('group');
  const requestedPnk = params.get('pnk');
  let group, draft, workflow, trackingSnapshot, trackingFields, plannedMonth, catalog = [], catalogLoaded = false, register = [];
  let dirty = false, saving = false, conflict = false, calcVersion = 0, timer;
  let referenceSuggestion = '', pendingCreate, savedUnits;
  const endpoint = () => API + '/' + encodeURIComponent(group.key);
  const pendingKey = () => 'stock-import-create:' + group.key;
  const setSavedState = text => {
    saveStatus.textContent = text;
    delete saveStatus.dataset.error;
  };

  function readStored(stored) {
    draft = stored.document;
    plannedMonth = stored.plannedMonth;
    savedUnits = stored.calculation.totals.units;
    trackingSnapshot = stored.tracking;
    trackingFields = {...draft.fields};
    workflow = stored.calculation.workflow;
  }

  function currentTracking() {
    if (!trackingSnapshot || draft.fields.trackingPilot !== 'true') return null;
    const sameReference = ['tracking', 'trackingType', 'carrier', 'trackingShippingLine']
      .every(key => draft.fields[key] === trackingFields?.[key]);
    return sameReference ? trackingSnapshot : null;
  }

  function signal(message, action) {
    notice.textContent = message;
    notice.toggleAttribute('data-error', Boolean(action));
    retry.hidden = !action;
    retry.onclick = action || null;
  }

  function updateHeading() {
    byId('importHeading').textContent = draft.fields.reference ? 'Import ' + draft.fields.reference :
      (draft.id ? draft.fields.title || 'Import fără referință' : 'Import nou');
    const state = byId('importState');
    state.replaceChildren();
    if (draft.fields.status) state.append(statusBadge(draft.fields.status));
    if (plannedMonth) {
      if (draft.fields.status) state.append(' · ');
      state.append('Sosire planificată în ' + arrivalMonth.format(new Date(plannedMonth + '-01T00:00:00Z')));
    }
  }

  function updateWorkflow() {
    const state = workflow?.state;
    const finalized = state === 'finalized';
    const badge = byId('importWorkflow');
    badge.replaceChildren();
    if (state) badge.append(document.createTextNode('Dosar '), workflowBadge(state));
    const confirmation = byId('importConfirmation');
    confirmation.replaceChildren();
    if (finalized) {
      const time = node('time', confirmationTime.format(new Date(workflow.finalizedAt)));
      time.dateTime = workflow.finalizedAt;
      confirmation.append(document.createTextNode('Confirmat de ' + workflow.finalizedBy + ', '), time);
    } else if (state === 'ready' && dirty) {
      confirmation.textContent = 'Salvează modificările pentru a finaliza dosarul.';
    }
    saveButton.hidden = finalized;
    saveButton.disabled = (!dirty && Boolean(draft.id)) || saving || conflict || finalized;
    deleteButton.hidden = !draft.id;
    deleteButton.disabled = dirty || saving || conflict;
    transitionButton.hidden = !finalized && state !== 'ready';
    transitionButton.textContent = finalized ? 'Redeschide' : 'Finalizează';
    transitionButton.disabled = !draft.id || dirty || saving || conflict;
  }

  function showMissingFields() {
    const messages = new Map((workflow?.missing || []).map(issue => [issue.field, issue.message]));
    for (const host of editor.querySelectorAll('[data-workflow-field]')) {
      const path = host.dataset.workflowField;
      const text = messages.get(path);
      let note = host.querySelector(':scope > .imports-missing');
      if (text) {
        if (!note) {
          note = node('small', null, 'imports-missing');
          note.id = 'missing-' + path;
          host.append(note);
        }
        note.textContent = text;
      } else {
        note?.remove();
      }
      const control = host.querySelector(':scope > :is(input, select)');
      if (control) {
        if (text) control.setAttribute('aria-describedby', note.id);
        else control.removeAttribute('aria-describedby');
      }
    }
    for (const section of sections.querySelectorAll('details')) {
      const count = section.querySelectorAll('.imports-missing').length;
      const marker = section.querySelector('.imports-section-count');
      marker.textContent = count ? count + ' de completat' : '';
      marker.hidden = !count;
    }
  }

  function changed() {
    dirty = true;
    conflict = false;
    updateHeading();
    setSavedState('Modificări nesalvate');
    workflow = null;
    updateWorkflow();
    scheduleCalculation();
  }

  function scheduleCalculation() {
    clearTimeout(timer);
    const version = ++calcVersion;
    costs.textContent = 'Se recalculează…';
    timer = setTimeout(async () => {
      try {
        const preview = !draft.id && referenceSuggestion && !draft.fields.reference
          ? {...draft, fields: {...draft.fields, reference: referenceSuggestion}} : draft;
        const calculation = await request(endpoint() + '/calculate', 'POST', preview);
        if (version === calcVersion) showCalculation(calculation);
      } catch (error) {
        if (version !== calcVersion) return;
        costs.replaceChildren(node('p', error.message, 'imports-error'), button('Reîncearcă calculul', scheduleCalculation));
      }
    }, 300);
  }

  function showRegister() {
    const holder = byId('importsList');
    const visible = searchRegister(register, search.value, filter.value);
    if (!visible.length) {
      holder.replaceChildren(node('p', filter.value ? 'Niciun import cu această stare pentru selecția curentă.' : search.value.trim() ? 'Niciun import pentru această căutare.' :
        'Această companie nu are încă importuri.', 'imports-empty'));
      return;
    }
    const headers = ['Import', 'Firma vânzătoare', 'Transport', 'Stare dosar', 'Comandă', 'Livrare / ETA', 'Bucăți'];
    const {wrap, body} = table(headers, 'imports-register-table');
    for (const entry of visible) {
      const row = body.insertRow();
      const link = node('a', entry.reference ? 'Import ' + entry.reference : entry.title || 'Fără referință', 'imports-reference');
      link.href = pageLink(group.key, entry.id);
      const first = row.insertCell();
      first.append(link);
      if (entry.title && entry.reference) first.append(node('span', entry.title, 'imports-subtext'));
      const delivery = deliveryDates(entry.arrivalDate, entry.eta, entry.tracking, null);
      if (entry.plannedMonth) delivery.push(['Luna planificată', arrivalMonth.format(new Date(entry.plannedMonth + '-01T00:00:00Z'))]);
      [entry.sellingCompany, entry.status, entry.workflow?.state, calendarDay(entry.orderDate), null, metric(entry.units)].forEach((value, index) => {
        const cell = row.insertCell();
        if (index === 1 && value) cell.append(statusBadge(value));
        else if (index === 2 && value) cell.append(workflowBadge(value));
        else if (index === 4 && delivery.length) {
          for (const [label, date] of delivery) cell.append(node('div', label + ' · ' + date));
        } else cell.textContent = value || '—';
        cell.dataset.label = headers[index + 1];
      });
    }
    holder.replaceChildren(wrap);
  }

  async function openRegister() {
    byId('newImport').href = pageLink(group.key, 'new');
    byId('newImport').hidden = false;
    byId('deletedImportsLink').href = trashLink(group.key);
    byId('deletedImportsLink').hidden = false;
    signal('Se încarcă registrul…');
    try {
      register = await request(endpoint() + '/imports');
      showRegister();
      byId('importsRegister').hidden = false;
      signal('');
    } catch (error) {
      signal(error.message, openRegister);
    }
  }

  async function openTrash(restored) {
    const back = byId('backToImports');
    back.href = pageLink(group.key);
    back.hidden = false;
    const holder = byId('deletedImportsList');
    signal('Se încarcă importurile șterse…');
    try {
      const imports = endpoint() + '/imports';
      const [dossiers, products] = await Promise.all([request(imports + '/deleted'), request(imports + '/deleted-products')]);
      const entries = dossiers.concat(products).sort((a, b) => Date.parse(b.deletedAt) - Date.parse(a.deletedAt));
      if (entries.length) {
        const headers = ['Import', 'Bucăți', 'Șters de', 'Data ștergerii', 'Ștergere definitivă', ''];
        const {wrap, body} = table(headers, 'imports-register-table');
        for (const entry of entries) {
          const row = body.insertRow();
          const first = row.insertCell();
          first.textContent = 'Import ' + entry.reference;
          if (entry.importId) {
            first.append(node('span', [entry.model, entry.pnk, entry.month].filter(Boolean).join(' · '), 'imports-subtext'));
          } else if (entry.title) first.append(node('span', entry.title, 'imports-subtext'));
          for (const value of [metric(entry.quantity ?? entry.units), entry.deletedBy ?? '—', confirmationTime.format(new Date(entry.deletedAt)),
              confirmationTime.format(new Date(entry.expiresAt))]) {
            const cell = row.insertCell();
            cell.dataset.label = headers[cell.cellIndex];
            cell.textContent = value;
          }
          const restore = button('Restabilește', async () => {
            holder.inert = true;
            try {
              const path = entry.importId ? imports + '/deleted-products/' : imports + '/';
              await request(path + encodeURIComponent(entry.id) + '/restore', 'POST', entry.importId ? {} : {revision: entry.revision});
              await openTrash(entry);
            } catch (error) {
              signal(error.message, () => openTrash());
            } finally {
              holder.inert = false;
            }
          });
          restore.setAttribute('aria-label', entry.importId ? 'Restabilește produsul ' + entry.pnk + ' din importul ' + entry.reference
            : 'Restabilește importul ' + entry.reference);
          row.insertCell().append(restore);
        }
        holder.replaceChildren(wrap);
      } else {
        holder.replaceChildren(node('p', 'Nu există importuri șterse în acest grup.', 'imports-empty'));
      }
      byId('importsTrash').hidden = false;
      signal('');
      if (restored) {
        const link = node('a', 'Deschide dosarul');
        link.href = pageLink(group.key, restored.importId ?? restored.id, restored.pnk);
        const label = restored.importId ? 'Produsul ' + restored.pnk + ' a fost restabilit în importul ' + restored.reference
          : 'Import ' + restored.reference + ' restabilit';
        notice.replaceChildren(label + ' · ', link);
      }
    } catch (error) {
      signal(error.message, () => openTrash(restored));
    }
  }

  // Empty document fields are omitted. Child decimal inputs keep their text precision through JSON.
  function field(owner, key, labelText, type = 'text', options, after) {
    const label = node('label', null, type === 'textarea' ? 'imports-wide' : '');
    const caption = node('span', labelText);
    label.append(caption);
    const input = node(type === 'select' ? 'select' : type === 'textarea' ? 'textarea' : 'input');
    const lineIndex = draft.lines.indexOf(owner);
    if (owner === draft.fields || lineIndex >= 0) {
      label.dataset.workflowField = owner === draft.fields ? 'fields.' + key : 'lines[' + lineIndex + '].' + key;
      caption.id = 'caption-' + label.dataset.workflowField;
      input.setAttribute('aria-labelledby', caption.id);
    }
    if (type === 'select') {
      input.add(new Option('—', ''));
      const entries = Array.isArray(options) ? options.map(value => [value, value]) : Object.entries(options);
      if (owner[key] && !entries.some(([val]) => val === owner[key])) entries.push([owner[key], owner[key]]);
      for (const [value, name] of entries) input.add(new Option(name, value));
    } else if (type === 'textarea') {
      input.rows = 3;
    } else {
      input.type = type;
      if (type === 'number') {
        const signed = (key === 'quantity' && lineIndex >= 0) ||
          ((key === 'ron' || key === 'usd') && draft.transfers.includes(owner));
        if (!signed) input.min = '0';
        input.step = key === 'transitDays' ? '1' : 'any';
      }
    }
    const automaticReference = owner === draft.fields && key === 'reference' && !draft.id;
    input.value = owner[key] ?? (automaticReference ? referenceSuggestion : '');
    if (automaticReference) input.placeholder = referenceSuggestion || 'Automat';
    input.name = key;
    input.required = key === 'reference' && draft.invoices.includes(owner);
    label.append(input);
    input.addEventListener(type === 'select' ? 'change' : 'input', () => {
      if (input.value === '' || (automaticReference && input.value.trim() === referenceSuggestion)) delete owner[key];
      else owner[key] = input.value;
      after?.();
      changed();
    });
    return label;
  }

  function grid(owner, descriptors) {
    const el = node('div', null, 'imports-grid');
    for (const spec of descriptors) el.append(field(owner, ...spec));
    return el;
  }

  function section(key, title, previous) {
    const el = node('details', null, 'imports-section');
    el.dataset.key = key;
    el.open = previous ? previous.has(key) : key === 'details';
    const summary = node('summary', title);
    summary.append(node('small', null, 'imports-section-count'));
    el.append(summary);
    const body = node('div', null, 'imports-body');
    el.append(body);
    sections.append(el);
    return body;
  }

  function checklist() {
    const checks = node('div', null, 'imports-checklist');
    for (const [key, title] of CHECKS) {
      const label = node('label', null, 'imports-check');
      const input = node('input');
      input.type = 'checkbox';
      input.name = key;
      input.checked = /^(true|da|1)$/i.test(draft.fields[key] || '');
      input.addEventListener('change', () => {
        draft.fields[key] = String(input.checked);
        changed();
      });
      label.append(input, document.createTextNode(title));
      checks.append(label);
    }
    return checks;
  }

  function addRows(body, array, name, emptyRow, rowFields, addLabel, after) {
    const container = node('div');
    const add = button(addLabel, () => {
      array.push({...emptyRow});
      redraw();
      changed();
      container.lastElementChild?.querySelector('input,select')?.focus();
    }, 'imports-add-row');
    function redraw() {
      container.replaceChildren();
      array.forEach((row, index) => {
        const card = node('div', null, 'imports-record');
        const heading = node('div', null, 'imports-card-heading');
        const title = name + ' ' + (index + 1);
        const remove = button('Elimină', () => {
          array.splice(index, 1);
          redraw();
          changed();
          add.focus();
        });
        remove.setAttribute('aria-label', 'Elimină ' + title.toLocaleLowerCase('ro'));
        heading.append(node('h4', title), remove);
        card.append(heading, rowFields(row, index));
        after?.(card, row);
        container.append(card);
      });
    }
    redraw();
    body.append(container, add);
    return redraw;
  }

  async function loadCatalog() {
    try {
      catalog = await request(endpoint() + '/products');
      catalogLoaded = true;
      if (!editor.hidden) renderSections();
      signal('');
    } catch (error) {
      signal('Catalogul de produse nu este disponibil. Poți introduce produsele manual. ' + error.message, loadCatalog);
    }
  }

  function productPicker(products, redraw) {
    const wrapper = node('div', null, 'imports-picker');
    const label = node('label', 'Adaugă din catalog');
    const input = node('input');
    input.type = 'search';
    input.placeholder = 'Caută model, PNK sau cod produs';
    input.disabled = !catalogLoaded;
    const results = node('div', null, 'imports-results');
    const status = node('p', '', 'imports-muted');
    status.setAttribute('role', 'status');
    input.addEventListener('input', () => {
      const term = input.value.trim().toLocaleLowerCase('ro');
      results.replaceChildren();
      status.textContent = '';
      if (!term) return;
      const matches = catalog.filter(product => [product.model, product.name, product.productCode, product.pnk]
        .some(value => String(value || '').toLocaleLowerCase('ro').includes(term)));
      if (!matches.length) status.textContent = 'Niciun produs găsit.';
      else if (matches.length > 15) status.textContent = 'Primele 15 rezultate. Restrânge căutarea pentru alte produse.';
      for (const product of matches.slice(0, 15)) {
        const title = [product.model || product.name, product.productCode, product.pnk].filter(Boolean).join(' · ');
        results.append(button(title, () => {
          const line = {productCode: product.productCode, model: product.model || product.name,
            pnk: product.pnk, dutyRate: product.dutyRate};
          applyPacking(line, product, draft.fields.method);
          products.push(line);
          input.value = '';
          results.replaceChildren();
          redraw();
          changed();
          status.textContent = 'Produs adăugat.';
          input.focus();
        }));
      }
    });
    label.append(input);
    wrapper.append(label, status, results);
    return wrapper;
  }

  function productRows(body) {
    const holder = node('div');
    const add = button('Adaugă produs manual', () => {
      draft.lines.push({});
      redraw();
      changed();
      const models = holder.querySelectorAll('input[name="model"]');
      models[models.length - 1]?.focus();
    });
    function redraw() {
      holder.replaceChildren();
      if (!draft.lines.length) return;
      const {wrap, body: rows} = table(['Model / denumire', 'Bucăți', 'Preț / buc. (USD)', 'Detalii poziție'], 'imports-product-table');
      draft.lines.forEach((line, index) => {
        const tr = rows.insertRow();
        const spec = [['model', 'Model / denumire'], ['quantity', 'Cantitate (buc.)', 'number'], ['unitUsd', 'Preț / buc. (USD)', 'number']];
        for (const descriptor of spec) tr.insertCell().append(field(line, ...descriptor));
        const actions = tr.insertCell();
        const detailRow = rows.insertRow();
        const detailCell = detailRow.insertCell();
        detailCell.colSpan = 4;
        detailRow.id = 'importPacking-' + index;
        detailRow.hidden = true;
        detailCell.append(grid(line, [
          ['productCode', 'Cod produs'], ['pnk', 'PNK'], ['piecesPerCarton', 'Bucăți / carton', 'number'],
          ['kgPerCarton', 'Greutate / carton (kg)', 'number'], ['m3PerCarton', 'Volum / carton (m³)', 'number'],
          ['dutyRate', 'Cotă vamală (ex. 0,06 = 6%)', 'number']
        ]));
        const toggle = button('Ambalare și coduri', () => {
          detailRow.hidden = !detailRow.hidden;
          toggle.setAttribute('aria-expanded', String(!detailRow.hidden));
        });
        toggle.setAttribute('aria-expanded', 'false');
        toggle.setAttribute('aria-controls', detailRow.id);
        const remove = button('Elimină', () => {
          draft.lines.splice(index, 1);
          redraw();
          changed();
          add.focus();
        });
        remove.setAttribute('aria-label', 'Elimină poziția ' + (index + 1));
        actions.append(toggle, remove);
      });
      holder.append(wrap);
    }
    redraw();
    body.append(productPicker(draft.lines, redraw), holder, add);
    return redraw;
  }

  function trackingControls(f) {
    const box = node('fieldset', null, 'imports-tracking');
    box.append(node('legend', 'Urmărirea transportului'));
    const controls = node('div', null, 'imports-grid');
    const pilot = node('input');
    pilot.type = 'checkbox';
    pilot.name = 'trackingPilot';
    const pilotLabel = node('label', null, 'imports-pilot');
    pilotLabel.append(pilot, document.createTextNode('Activează sincronizarea pilot pentru acest import'));
    const note = node('p', null, 'imports-muted');
    note.id = 'trackingPilotNote';
    pilot.setAttribute('aria-describedby', note.id);
    pilot.addEventListener('change', () => {
      if (pilot.checked) f.trackingPilot = 'true';
      else delete f.trackingPilot;
      refresh();
      changed();
    });
    function referenceChanged() {
      delete f.trackingPilot;
      refresh();
    }
    const number = field(f, 'tracking', 'Număr de urmărire', 'textarea', null, referenceChanged);
    number.querySelector('textarea').rows = 2;  // Preserve separators when several numbers are pasted.
    number.classList.remove('imports-wide');
    const type = field(f, 'trackingType', 'Tipul numărului', 'select', TRACKING_TYPES, referenceChanged);
    type.querySelector('option').textContent = 'Detectare automată';
    const line = field(f, 'trackingShippingLine', 'Cod SCAC al liniei maritime (opțional)', 'text', null, referenceChanged);
    controls.append(number, type, line, field(f, 'trackingLink', 'Link de urmărire', 'text', null, refresh));
    const hint = node('p', null, 'imports-muted');
    hint.setAttribute('role', 'status');
    const link = node('a', 'Urmărește transportul');
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    const details = node('div', null, 'imports-tracking-detail');
    details.id = 'trackingDetail';
    const toggle = button('Urmărește transportul', () => {
      details.hidden = !details.hidden;
      toggle.setAttribute('aria-expanded', String(!details.hidden));
    });
    toggle.setAttribute('aria-controls', details.id);
    toggle.setAttribute('aria-expanded', 'false');
    box.append(controls, hint, link, toggle, details, pilotLabel, note);

    function refresh() {
      const ref = trackingReference(f);
      const snapshot = currentTracking();
      const url = trackingUrl(f, snapshot);
      const manual = Boolean(f.trackingLink?.trim());
      const sea = Boolean(ref.kind && ref.kind !== 'AWB');
      const inline = sea && !url;
      line.hidden = !sea && !f.trackingShippingLine && !['CONTAINER', 'MBL', 'BOOKING'].includes(f.trackingType);
      hint.textContent = [manual && !url && 'Introdu un link complet care începe cu https:// sau http://.',
        f.tracking?.trim() && ref.message].filter(Boolean).join(' ');
      hint.hidden = !hint.textContent;
      link.hidden = !url;
      if (url) link.href = url;
      else link.removeAttribute('href');
      toggle.hidden = !inline;
      details.hidden = inline ? toggle.getAttribute('aria-expanded') !== 'true' : !snapshot;
      details.replaceChildren();
      if (sea) details.append(node('p', TRACKING_TYPES[ref.kind] + ' · ' + ref.number));
      if (snapshot) {
        const state = TRACKING_STATES[snapshot.state] || snapshot.state;
        const status = SHIPMENT_STATUSES[snapshot.status] || snapshot.status;
        if (state) details.append(node('p', [state, sea ? 'ShipsGo' : snapshot.provider, status].filter(Boolean).join(' · ')));
        if (snapshot.message) details.append(node('p', snapshot.message, 'imports-muted'));
        if (sea && snapshot.port && (f.arrivalDate || !(snapshot.etaFrom || snapshot.etaTo))) {
          details.append(node('p', 'Port de descărcare · ' + snapshot.port));
        }
        for (const [label, value] of deliveryDates(null, null, snapshot, /^da$/i.test(f.twoStop?.trim()))) {
          if (f.arrivalDate && !snapshot.deliveredOn) continue;
          details.append(node('p', label + ' · ' + value));
        }
        const updated = snapshot.lastUpdated && new Date(snapshot.lastUpdated);
        if (updated && Number.isFinite(updated.getTime())) {
          const time = node('time', confirmationTime.format(updated));
          time.dateTime = snapshot.lastUpdated;
          const timestamp = node('p', 'Ultima actualizare · ', 'imports-muted');
          timestamp.append(time);
          details.append(timestamp);
        }
      } else if (sea) {
        details.append(node('p', 'Activează pilotul și salvează importul pentru a primi starea transportului și data estimată a sosirii în port.', 'imports-muted'));
      }
      pilot.checked = f.trackingPilot === 'true';
      pilot.disabled = workflow?.state === 'finalized' || (!ref.kind && !pilot.checked);
      const provider = sea ? 'ShipsGo' : '17TRACK';
      note.textContent = ref.kind ? 'După activare și salvare, numărul este transmis către ' + provider + '.' : '';
      if (sea) note.textContent += ' O înregistrare nouă la ShipsGo consumă un credit.';
      note.hidden = !note.textContent;
    }
    refresh();
    return {box, refresh, referenceChanged};
  }

  function renderSections() {
    const open = sections.children.length ? new Set([...sections.children].filter(s => s.open).map(s => s.dataset.key)) : null;
    sections.replaceChildren();
    const f = draft.fields;
    const basic = section('details', 'Detalii și transport', open);
    const tracking = trackingControls(f);
    function switchMethod() {
      for (const key of ['densityThreshold', 'transitDays']) {
        delete f[key];
        basic.querySelector('[name="' + key + '"]').value = '';
      }
      for (const line of draft.lines) {
        const product = catalog.find(p => line.productCode && p.productCode === line.productCode);
        applyPacking(line, product || {}, f.method);
      }
      drawProducts();
    }
    basic.append(grid(f, [
      ['reference', 'Referință import'], ['title', 'Denumire'], ['type', 'Tip import', 'select', ['Aprovizionare', 'Mostre']],
      ['sellingCompany', 'Firma vânzătoare', 'select', group.companies], ['status', 'Status transport', 'select', STATUS],
      ['orderDate', 'Data plasării comenzii', 'date'], ['shipDate', 'Data expedierii', 'date'], ['arrivalDate', 'Data livrării', 'date', null, tracking.refresh],
      ['method', 'Metodă de transport', 'select', METHODS, switchMethod], ['carrier', 'Transportator', 'text', null, tracking.referenceChanged], ['address', 'Adresa de livrare'],
      ['lot', 'Număr lot'],
      ['transitDays', 'Durată estimată de transport (zile)', 'number'],
      ['densityThreshold', 'Prag de densitate (kg/m³)', 'number'], ['notes', 'Observații', 'textarea']
    ]), tracking.box);
    const products = section('products', 'Produse', open);
    const productsMessage = node('div', null, 'imports-group-issue');
    productsMessage.dataset.workflowField = 'lines';
    products.append(productsMessage);
    const drawProducts = productRows(products);
    const finance = section('finance', 'Plăți și facturi', open);
    finance.append(grid(f, [
      ['invoicedBy', 'Facturat de'], ['purchaseRate', 'Curs achiziție RON/USD', 'number'],
      ['freightUsd', 'Transport facturat (USD)', 'number'], ['freightRon', 'Transport facturat (RON)', 'number'],
      ['freightRate', 'Curs transport RON/USD', 'number']
    ]));
    finance.append(node('h4', 'Transferuri'), node('p',
      'Introdu ambele sume pentru a calcula cursul efectiv RON/USD. Dacă ai o singură sumă, introdu cursul pentru a calcula echivalentul în cealaltă monedă.',
      'imports-muted'));
    addRows(finance, draft.transfers, 'Transferul', {kind: 'purchase'}, t => grid(t, [
      ['kind', 'Tip transfer', 'select', PAYMENTS], ['date', 'Data transferului', 'date'], ['reference', 'Referință / bancă'],
      ['ron', 'Valoare (RON)', 'number'], ['usd', 'Valoare (USD)', 'number'], ['rate', 'Curs RON/USD', 'number']
    ]), 'Adaugă transfer');
    finance.append(node('h4', 'Facturi'));
    addRows(finance, draft.invoices, 'Factura', {kind: 'purchase'}, invoice => grid(invoice, [
      ['kind', 'Tip factură', 'select', {purchase: 'Achiziție', freight: 'Transport'}], ['reference', 'Număr factură']
    ]), 'Adaugă factură');
    const customs = section('customs', 'Vamă și recepție', open);
    customs.append(grid(f, [
      ['dviNumber', 'Număr DVI'], ['dviDate', 'Data DVI', 'date'], ['nir', 'Număr NIR'], ['receiptRequest', 'Cerere de recepție'],
      ['vatRate', 'Cotă TVA (ex. 0,21 = 21%)', 'number'],
      ['twoStop', 'Livrare în două etape', 'select', ['Da', 'Nu'], tracking.refresh], ['packaging', 'Ambalaje comandate', 'select', ['Da', 'Nu']],
      ['deposit', 'Plată din depozit bănesc', 'select', ['Da', 'Nu']]
    ]), checklist(), node('h4', 'Poziții TARIC'));
    addRows(customs, draft.taric, 'Poziția TARIC', {}, t => grid(t, [
      ['code', 'Cod TARIC'], ['netKg', 'Masă netă (kg)', 'number'], ['grossKg', 'Masă brută (kg)', 'number'], ['quantity', 'Cantitate', 'number']
    ]), 'Adaugă poziție TARIC');
    if (workflow?.state === 'finalized') {
      for (const control of sections.querySelectorAll('input, textarea, select, button:not([aria-controls])')) control.disabled = true;
    }
    showMissingFields();
  }

  function showCalculation(c) {
    workflow = c.workflow;
    updateWorkflow();
    costs.replaceChildren();
    const totals = node('dl', null, 'imports-totals');
    function addTotal(label, value, workflowField) {
      const block = node('div');
      if (workflowField) block.dataset.workflowField = workflowField;
      block.append(node('dt', label), node('dd', value));
      totals.append(block);
    }
    function addMetric(label, value, unit) {
      if (value != null) addTotal(label, metric(value) + ' ' + unit);
    }
    addMetric('Cantitate', c.totals.units, 'buc.');
    addTotal('Total cu TVA', metric(c.totals.totalRon, true) + ' RON', 'totals.totalRon');
    addMetric('Curs achiziție', c.totals.weightedPurchaseRate, 'RON/USD');
    addMetric('Curs transport', c.totals.weightedFreightRate, 'RON/USD');
    addMetric('Greutate', c.totals.kg, 'kg');
    addMetric('Volum', c.totals.m3, 'm³');
    for (const [label, date] of deliveryDates(draft.fields.arrivalDate, c.eta, currentTracking(), /^da$/i.test(draft.fields.twoStop?.trim()))) {
      addTotal(label, date);
    }
    addMetric('Durată producție', c.totals.productionDays, 'zile');
    addMetric('Durată transport efectivă', c.totals.actualTransitDays, 'zile');
    costs.append(totals);
    const payments = table(['Cost', 'Datorat (RON)', 'Plătit (RON)', 'Sold (RON)', 'Datorat (USD)', 'Plătit (USD)', 'Sold (USD)']);
    for (const [kind, title] of Object.entries(PAYMENTS)) {
      const row = payments.body.insertRow();
      const label = row.insertCell();
      label.textContent = title;
      if (kind !== 'purchase' && c.totals[kind + 'Ron'] != null) {
        label.append(node('span', c.totals[kind + 'PaidRon'] == null ? 'Estimat' : 'Pe baza plății', 'imports-subtext'));
      }
      for (const suffix of ['Ron', 'PaidRon', 'BalanceRon', 'Usd', 'PaidUsd', 'BalanceUsd']) {
        const key = kind === 'freight' && suffix === 'Ron' ? 'freightBilledRon' : kind + suffix;
        row.insertCell().textContent = metric(c.totals[key], true);
      }
    }
    costs.append(node('h4', 'Situația plăților'), payments.wrap);
    if (c.freightBasis) costs.append(node('p', 'Transport repartizat după ' + (c.freightBasis === 'kg' ? 'greutate (kg).' : 'volum (m³).'), 'imports-muted'));
    if (c.lines.length) {
      const {wrap, body} = table(['Produs', 'Achiziție / buc. (RON)', 'Transport / buc. (RON)', 'Vamă / buc. (RON)', 'TVA / buc. (RON)', 'Total / buc. (RON)']);
      c.lines.forEach((line, i) => {
        const tr = body.insertRow();
        tr.insertCell().textContent = draft.lines[i]?.model || 'Poziția ' + (i + 1);
        for (const key of ['purchaseUnitRon', 'freightUnitRon', 'dutyUnitRon', 'vatUnitRon', 'landedUnitRon']) tr.insertCell().textContent = metric(line[key]);
      });
      costs.append(wrap);
    }
    if (c.warnings.length) {
      const warnings = node('ul', null, 'imports-muted');
      for (const warning of c.warnings) warnings.append(node('li', warning));
      costs.append(warnings);
    }
    showMissingFields();
  }

  async function openDocument(id) {
    const back = byId('backToImports');
    back.href = pageLink(group.key);
    back.hidden = false;
    signal('Se încarcă importul…');
    try {
      if (id === 'new') {
        pendingCreate = JSON.parse(sessionStorage.getItem(pendingKey()));
        if (pendingCreate) {
          draft = pendingCreate.document;
          sections.inert = true;
          setSavedState('Salvarea anterioară nu a fost confirmată. Apasă „Salvează” pentru același import.');
        } else {
          draft = newDocument();
          if (group.key === 'S') draft.fields.vatRate = '0.21';
          if (group.companies.length === 1) draft.fields.sellingCompany = group.companies[0];
          referenceSuggestion = (await request(endpoint() + '/imports/next-reference')).reference;
        }
      } else {
        const saved = await request(endpoint() + '/imports/' + encodeURIComponent(id));
        readStored(saved);
        showCalculation(saved.calculation);
      }
      await loadCatalog();
      renderSections();
      editor.hidden = false;
      updateHeading();
      if (!draft.id) scheduleCalculation();
      updateWorkflow();
      if (draft.id && requestedPnk) {
        const index = draft.lines.findIndex(line => line.pnk === requestedPnk);
        if (index >= 0) {
          const quantity = sections.querySelector(`[data-workflow-field="lines[${index}].quantity"] input`);
          quantity.closest('details').open = true;
          quantity.scrollIntoView({block: 'center'});
          if (!quantity.disabled) quantity.focus({preventScroll: true});
        }
      }
    } catch (error) {
      if (error.status === 404 && id !== 'new') {
        signal(error.message + ' ');
        const deleted = node('a', 'Vezi importurile șterse');
        deleted.href = trashLink(group.key);
        notice.append(deleted);
      } else {
        signal(error.message, () => openDocument(id));
      }
    }
  }

  async function save(event) {
    event.preventDefault();
    if ((!dirty && draft.id) || saving || conflict || workflow?.state === 'finalized') return;
    const url = endpoint() + '/imports' + (draft.id ? '/' + encodeURIComponent(draft.id) : '');
    await submitChange(url, draft.id ? 'PUT' : 'POST', draft, 'Se salvează…', 'Salvat');
  }

  async function deleteImport() {
    if (!draft.id || dirty || saving || conflict) return;
    const identity = 'importul ' + draft.fields.reference + ' (' + metric(savedUnits) + ' buc.)';
    if (!window.confirm('Ștergi ' + identity + '? Poți restabili dosarul din „Importuri șterse” timp de trei luni.')) return;
    saving = true;
    editor.inert = groupSelect.disabled = true;
    setSavedState('Se șterge importul…');
    try {
      await request(endpoint() + '/imports/' + encodeURIComponent(draft.id) + '/delete', 'POST', {revision: draft.revision});
      saving = false;
      location.replace(trashLink(group.key));
    } catch (error) {
      saveStatus.textContent = error.message + ' ';
      const link = node('a', 'Vezi importurile șterse');
      link.href = trashLink(group.key);
      saveStatus.append(link);
      saveStatus.dataset.error = '';
    } finally {
      saving = false;
      editor.inert = groupSelect.disabled = false;
      updateWorkflow();
    }
  }

  async function changeWorkflow() {
    if (!draft.id || dirty || saving || conflict) return;
    const reopen = workflow?.state === 'finalized';
    if (!reopen && workflow?.state !== 'ready') return;
    const url = endpoint() + '/imports/' + encodeURIComponent(draft.id) + (reopen ? '/reopen' : '/finalize');
    await submitChange(url, 'POST', {revision: draft.revision},
      reopen ? 'Se redeschide…' : 'Se finalizează…', reopen ? 'Dosar redeschis' : 'Dosar finalizat');
  }

  async function submitChange(url, method, payload, pendingText, successText) {
    const creating = !draft.id;
    saving = true;
    clearTimeout(timer);
    ++calcVersion;
    editor.inert = true;
    groupSelect.disabled = true;
    setSavedState(pendingText);
    try {
      if (creating && !pendingCreate) {
        pendingCreate = {requestId: crypto.randomUUID(), document: payload};
        sessionStorage.setItem(pendingKey(), JSON.stringify(pendingCreate));
      }
      const stored = await request(url, method, payload, creating ? pendingCreate.requestId : undefined);
      if (creating) {
        sessionStorage.removeItem(pendingKey());
        pendingCreate = null;
      }
      readStored(stored);
      dirty = false;
      history.replaceState(null, '', pageLink(group.key, draft.id, requestedPnk));
      updateHeading();
      renderSections();
      showCalculation(stored.calculation);
      setSavedState(successText);
    } catch (error) {
      if (creating && error.status >= 400 && error.status < 500 && error.status !== 408) {
        sessionStorage.removeItem(pendingKey());
        pendingCreate = null;
      }
      conflict = !creating && error.status === 409;
      saveStatus.textContent = creating && pendingCreate
        ? 'Salvarea nu a fost confirmată. Apasă din nou „Salvează” pentru același import.' : error.message;
      if (conflict && draft.id) {
        saveStatus.append(document.createTextNode(' '));
        const reload = node('a', 'Deschide versiunea salvată într-o filă nouă');
        reload.href = pageLink(group.key, draft.id, requestedPnk);
        reload.target = '_blank';
        reload.rel = 'noopener';
        saveStatus.append(reload);
      }
      saveStatus.dataset.error = '';
    } finally {
      saving = false;
      editor.inert = false;
      sections.inert = Boolean(pendingCreate);
      groupSelect.disabled = false;
      updateWorkflow();
    }
  }

  async function start() {
    try {
      signal('Se încarcă firmele…');
      const groups = await request(API + '/groups');
      groupSelect.replaceChildren(...groups.map(item => new Option(GROUP_NAMES[item.key] || item.key, item.key)));
      if (!groups.length) {
        signal('Nu sunt disponibile companii.');
        return;
      }
      group = requestedGroup ? groups.find(item => item.key === requestedGroup) : groups.find(item => item.key === 'S') || groups[0];
      groupSelect.disabled = false;
      if (!group) {
        groupSelect.prepend(new Option('Alege o companie', '', true, true));
        signal('Compania din adresă nu este disponibilă.');
        return;
      }
      groupSelect.value = group.key;
      const id = params.get('import');
      const deleted = !id && params.get('view') === 'deleted';
      if (!requestedGroup) history.replaceState(null, '', deleted ? trashLink(group.key) : pageLink(group.key, id, requestedPnk));
      if (id) await openDocument(id);
      else if (deleted) await openTrash();
      else await openRegister();
    } catch (error) {
      signal(error.message, start);
    }
  }

  groupSelect.addEventListener('change', () => {
    const next = groupSelect.value;
    if (!next) return;
    groupSelect.value = group?.key || '';
    location.assign(params.get('view') === 'deleted' ? trashLink(next) : pageLink(next));
  });
  search.addEventListener('input', showRegister);
  for (const [state, label] of Object.entries(WORKFLOW_LABELS)) filter.add(new Option(label, state));
  filter.addEventListener('change', showRegister);
  transitionButton.addEventListener('click', changeWorkflow);
  deleteButton.addEventListener('click', deleteImport);
  editor.addEventListener('submit', save);
  editor.addEventListener('invalid', e => {
    const section = e.target.closest('details');
    if (section) section.open = true;
    const packing = e.target.closest('tr[hidden]');
    if (packing) editor.querySelector('[aria-controls="' + packing.id + '"]')?.click();
  }, true);
  window.addEventListener('beforeunload', e => {
    if (dirty || saving) { e.preventDefault(); e.returnValue = ''; }
  });
  window.addEventListener('pageshow', event => {
    if (!event.persisted || !group) return;
    if (!byId('importsRegister').hidden) openRegister();
    else if (!byId('importsTrash').hidden) openTrash();
  });
  start();
}

if (typeof document !== 'undefined' && document.getElementById('stockImports')) main();
