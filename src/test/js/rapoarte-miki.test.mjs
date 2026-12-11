import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {runInNewContext} from 'node:vm';

const script = readFileSync(new URL('../../main/resources/static/js/rapoarte-miki.js', import.meta.url), 'utf8');

function element(properties = {}) {
  const attributes = new Map();
  return Object.assign(new EventTarget(), {
    setAttribute: (name, value) => attributes.set(name, value),
    getAttribute: name => attributes.get(name),
    removeAttribute: name => attributes.delete(name)
  }, properties);
}

function reportSearch(value = '') {
  const opened = [];
  const options = [
    ['partial', '240. Aparate'],
    ['first', '24. Mașini de găurit'],
    ['second', '24. Mașini de găurit'],
    ['other', '35. Cabluri']
  ].map(([id, title]) => element({
    id, dataset: {mikiTitle: title}, click: () => opened.push(id), scrollIntoView() {}
  }));
  const input = element({value});
  const status = element();
  const results = element({
    id: 'mikiSearchResults',
    querySelectorAll: () => options,
    replaceChildren(...children) { this.children = children; }
  });
  const elements = {'#mikiReportSearch': input, '#mikiSearchResults': results, '[data-miki-search-status]': status};
  const root = {querySelector: selector => elements[selector], contains: target => Object.values(elements).includes(target)};
  const document = element({querySelector: () => root});
  runInNewContext(script, {document});

  return {
    input, status, opened,
    matches: () => results.hidden ? [] : results.children.map(option => option.id),
    type(text) {
      input.value = text;
      input.dispatchEvent(new Event('input'));
    },
    press(key) {
      input.dispatchEvent(Object.assign(new Event('keydown', {cancelable: true}), {key}));
    },
    clickOutside: () => document.dispatchEvent(new Event('pointerdown'))
  };
}

test('category search ranks exact codes first and opens the highlighted file even if titles match', () => {
  const picker = reportSearch();
  assert.equal(picker.input.getAttribute('aria-expanded'), 'false');
  picker.type('024.');
  assert.deepEqual(picker.matches(), ['first', 'second', 'partial']);
  assert.equal(picker.input.getAttribute('aria-activedescendant'), 'first');
  picker.press('ArrowDown');
  assert.equal(picker.input.getAttribute('aria-activedescendant'), 'second');
  picker.press('Enter');
  assert.deepEqual(picker.opened, ['second']);
});

test('legacy queries prefill the search and clearing restores the whole catalog', () => {
  const picker = reportSearch('MASINI DE GAURIT');
  assert.deepEqual(picker.matches(), ['first', 'second']);
  picker.type('inexistent');
  assert.deepEqual(picker.matches(), []);
  assert.equal(picker.status.hidden, false);
  assert.match(picker.status.textContent, /Nu există rapoarte/);
  picker.press('Enter');
  assert.deepEqual(picker.opened, []);
  picker.type('');
  assert.deepEqual(picker.matches(), ['partial', 'first', 'second', 'other']);
  assert.equal(picker.status.hidden, true);
  picker.press('Escape');
  assert.equal(picker.input.getAttribute('aria-expanded'), 'false');
  picker.press('ArrowUp');
  assert.equal(picker.input.getAttribute('aria-activedescendant'), 'other');
  picker.clickOutside();
  assert.equal(picker.input.getAttribute('aria-expanded'), 'false');
});
