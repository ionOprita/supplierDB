import assert from 'node:assert/strict';
import test from 'node:test';
import {applyPacking, deliveryDates, pageLink, searchRegister, trackingReference, trackingUrl} from '../../main/resources/static/js/importuri.js';

test('company and record remain distinct URL parameters', () => {
  for (const [group, id] of [['S', 'new'], ['Z', null], ['K', 'a&b']]) {
    const url = new URL(pageLink(group, id), 'https://example.test');
    assert.equal(url.pathname, '/private/importuri');
    assert.equal(url.searchParams.get('group'), group);
    assert.equal(url.searchParams.get('import'), id);
  }
});

test('a product link encodes the PNK separately and only targets an existing dossier', () => {
  const pnk = 'D+52&B';
  const url = new URL(pageLink('S', 'shipment-2', pnk), 'https://example.test');
  assert.equal(url.searchParams.get('pnk'), pnk);
  assert.equal(url.searchParams.get('import'), 'shipment-2');
  assert.equal(pageLink('S', null, pnk), '/private/importuri?group=S');
  assert.equal(pageLink('S', 'new', pnk), '/private/importuri?group=S&import=new');
});

test('register search finds alphanumeric references, Romanian labels and zero-quantity imports', () => {
  const sample = [{reference: '49A', units: 0}, {reference: '12 + 13', title: 'Mașini de găurit'}];
  assert.deepEqual(searchRegister(sample, '49a'), [sample[0]]);
  assert.deepEqual(searchRegister(sample, 'masini de gaurit'), [sample[1]]);
  assert.deepEqual(searchRegister(sample, '0'), [sample[0]]);
  assert.deepEqual(searchRegister(sample, '  '), sample);
});

test('register combines workflow state with text and keeps delivery distinct from confirmation', () => {
  const rows = [
    {reference: '12A', status: 'Livrat', workflow: {state: 'incomplete'}},
    {reference: '12B', status: 'Livrat', workflow: {state: 'ready'}},
    {reference: '14', status: 'Comandat', workflow: {state: 'in_progress'}},
    {reference: '15', status: 'Livrat', workflow: {state: 'finalized'}}
  ];
  assert.deepEqual(searchRegister(rows, '12', 'incomplete'), [rows[0]]);
  assert.deepEqual(searchRegister(rows, 'livrat', 'ready'), [rows[1]]);
  assert.deepEqual(searchRegister(rows, 'in curs'), [rows[2]]);
  assert.deepEqual(searchRegister(rows, '', 'finalized'), [rows[3]]);
  const sea = {tracking: {number: 'CSQU3054383', port: 'Constanța', etaTo: '2027-01-03'}};
  for (const search of ['constanta', 'csqu3054383', '2027-01-03']) {
    assert.deepEqual(searchRegister([...rows, sea], search), [sea]);
  }
  assert.deepEqual(searchRegister(rows, '12', 'finalized'), []);
});

test('switching mode copies the new packing snapshot and clears unsupported measurements', () => {
  const line = {unitUsd: '123.456789123456789', quantity: '0', kgPerCarton: '12', m3PerCarton: '5'};
  const product = {packing: {AIR: {piecesPerCarton: '40', kgPerCarton: '10.1234567890123456', m3PerCarton: '0'}}};
  applyPacking(line, product, 'AIR');
  assert.equal(line.kgPerCarton, '10.1234567890123456');
  assert.equal(line.m3PerCarton, '0');
  applyPacking(line, product, 'SEA');
  for (const key of ['piecesPerCarton', 'kgPerCarton', 'm3PerCarton']) assert.equal(line[key], null);
  assert.equal(line.unitUsd, '123.456789123456789');
  assert.equal(line.quantity, '0');
});

test('a safe manual link wins even for historical multiline numbers and unsafe links stay inert', () => {
  const fields = {carrier: 'GLS', tracking: 'ABC123\nDEF456', trackingLink: ' https://transport.example/track/1?a=2 '};
  assert.equal(trackingUrl(fields), 'https://transport.example/track/1?a=2');
  for (const bad of ['javascript:alert(1)', '//transport.example/1', 'data:text/html,test', 'https:wrong', 'x']) {
    assert.equal(trackingUrl({...fields, tracking: '00123456', trackingLink: bad}), null);
  }
  assert.equal(trackingUrl({trackingLink: 'http://example.test/'}), 'http://example.test/');
});

test('one known parcel generates a number-specific link while ambiguous numbers require an explicit type', () => {
  for (const [carrier, url] of [
    ['GLS România', 'https://gls-group.com/RO/en/parcel-tracking/?match='],
    ['DHL Express', 'https://www.dhl.com/ro-ro/home/tracking.html?tracking-id='],
    ['Federal Express', 'https://www.fedex.com/fedextrack/?trknbr='],
    ['UPS Romania', 'https://www.ups.com/track?tracknum=']
  ]) assert.equal(trackingUrl({carrier, tracking: '00001234'}), url + '00001234');
  assert.equal(trackingUrl({tracking: '1z999aa10123456784'}), 'https://www.ups.com/track?tracknum=1Z999AA10123456784');
  assert.equal(trackingUrl({carrier: 'Europrim', tracking: '00001234'}), null);
  assert.equal(trackingUrl({carrier: 'GLS'}), null);
  assert.equal(trackingUrl({carrier: 'GLS', tracking: '0123'}), null);
  assert.equal(trackingUrl({tracking: '00001234', trackingType: 'AWB'}), 'https://t.17track.net/en#nums=00001234');
});

test('container checksum, house bills, compound numbers, and SCAC are checked before offering enrollment', () => {
  assert.deepEqual(trackingReference({tracking: ' csqu 305438-3 ', carrier: 'Europrim', trackingShippingLine: 'mscu'}),
    {kind: 'CONTAINER', number: 'CSQU3054383', carrier: null});
  for (const tracking of ['HBL123456', 'House B/L 12345', 'VOYAGE123', 'NAVĂ TEST QX999W',
    'ABC123,DEF456', 'ABC123\nDEF456', 'ABC123 / DEF456', 'ABC123;DEF456']) {
    assert.ok(trackingReference({tracking, trackingType: 'BOOKING'}).message);
    assert.equal(trackingUrl({tracking, carrier: 'FedEx'}), null);
  }
  assert.ok(trackingReference({tracking: 'CSQU3054384'}).message);
  assert.ok(trackingReference({tracking: 'CSQU3054383', trackingType: 'AWB'}).message);
  for (const kind of ['MBL', 'BOOKING']) {
    const fields = {tracking: 'MSCU123456', trackingType: kind};
    assert.equal(trackingReference({...fields, trackingShippingLine: 'SG_MSCU'}).kind, kind);
    assert.ok(trackingReference({...fields, trackingShippingLine: 'Europrim'}).message);
    assert.equal(trackingReference({...fields, tracking: 'ABC/000123'}).kind, kind);
    assert.equal(trackingUrl(fields), null);
    const snapshot = {kind, number: fields.tracking, trackingUrl: 'https://ocean.example/ship/1'};
    assert.equal(trackingUrl(fields, snapshot), snapshot.trackingUrl);
    assert.equal(trackingUrl({...fields, trackingLink: 'https://manual.example/'}, snapshot), 'https://manual.example/');
    assert.equal(trackingUrl(fields, {...snapshot, number: 'OTHER100'}), null);
    assert.equal(trackingUrl(fields, {...snapshot, trackingUrl: 'javascript:alert(1)'}), null);
  }
});

test('port and parcel ETAs, actual receipt and transit estimates retain their meanings', () => {
  const ship = {provider: 'SHIPSGO', etaFrom: '2027-01-03', etaTo: '2027-01-03', port: 'Constanța', deliveredOn: '2027-01-03'};
  const parcel = {provider: '17TRACK', etaFrom: '2027-01-03', etaTo: '2027-01-05'};
  const fallback = ['Livrare estimată prin tranzit', '10.01.2027'];
  assert.deepEqual(deliveryDates(null, '2027-01-10', ship), [['ETA în port · Constanța', '03.01.2027'], fallback]);
  assert.deepEqual(deliveryDates(null, '2027-01-10', parcel), [['ETA la destinatar', '03.01.2027 – 05.01.2027']]);
  assert.deepEqual(deliveryDates('2027-01-08', '2027-01-10', parcel), [['Data livrării', '08.01.2027']]);
  const delivered = {...parcel, deliveredOn: '2027-01-05'};
  assert.deepEqual(deliveryDates(null, '2027-01-10', delivered, true), [['Etapă livrată de curier', '05.01.2027'], fallback]);
  assert.deepEqual(deliveryDates('2027-01-08', null, delivered, true), [
    ['Data livrării', '08.01.2027'], ['Etapă livrată de curier', '05.01.2027']
  ]);
  assert.deepEqual(deliveryDates(null, '2027-01-10', {provider: '17TRACK', state: 'PENDING'}), [fallback]);
});
