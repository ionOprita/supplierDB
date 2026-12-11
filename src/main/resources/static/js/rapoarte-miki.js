function normalize(value) {
  return value.trim().normalize('NFD').replace(/\p{M}/gu, '').toLocaleLowerCase('ro');
}

function categoryCode(value) {
  return value.replace(/^0+(?=\d)/, '');
}

function matchingReports(reports, query) {
  const term = normalize(query);
  const number = /^(\d+)\s*\.?$/.exec(term);
  if (!number) return reports.filter(report => report.title.includes(term));

  const code = categoryCode(number[1]);
  const exact = [];
  const partial = [];
  for (const report of reports) {
    if (report.category === code) exact.push(report);
    else if (report.category.startsWith(code)) partial.push(report);
  }
  return [...exact, ...partial];
}

function initializeReportSearch(search) {
  const input = search.querySelector('#mikiReportSearch');
  const results = search.querySelector('#mikiSearchResults');
  const status = search.querySelector('[data-miki-search-status]');
  const reports = Array.from(results.querySelectorAll('[data-miki-result]'), link => {
    const title = normalize(link.dataset.mikiTitle);
    const category = /^(\d+)\s*\./.exec(title)?.[1] ?? '';
    link.setAttribute('role', 'option');
    link.setAttribute('aria-selected', 'false');
    link.tabIndex = -1;
    return {link, title, category: categoryCode(category)};
  });
  let matches = [];
  let activeIndex = -1;

  function setActive(index, scroll = false) {
    matches[activeIndex]?.link.setAttribute('aria-selected', 'false');
    const option = matches[index]?.link;
    activeIndex = option ? index : -1;
    if (option) {
      option.setAttribute('aria-selected', 'true');
      input.setAttribute('aria-activedescendant', option.id);
      if (scroll) option.scrollIntoView({block: 'nearest'});
    } else {
      input.removeAttribute('aria-activedescendant');
    }
  }

  function closeResults() {
    setActive(-1);
    results.hidden = true;
    status.hidden = true;
    status.textContent = '';
    input.setAttribute('aria-expanded', 'false');
  }

  function showResults() {
    setActive(-1);
    matches = matchingReports(reports, input.value);
    results.replaceChildren(...matches.map(report => report.link));
    results.hidden = matches.length === 0;
    status.hidden = !results.hidden;
    status.textContent = results.hidden ? 'Nu există rapoarte pentru această căutare.' : '';
    input.setAttribute('aria-expanded', String(!results.hidden));
    results.scrollTop = 0;
    if (input.value.trim()) setActive(0);
  }

  function isClosed() {
    return results.hidden && status.hidden;
  }

  results.setAttribute('role', 'listbox');
  results.setAttribute('aria-label', 'Rapoarte găsite');
  input.setAttribute('aria-autocomplete', 'list');
  input.setAttribute('aria-controls', results.id);
  closeResults();
  input.setAttribute('role', 'combobox');

  input.addEventListener('focus', showResults);
  input.addEventListener('input', showResults);
  input.addEventListener('click', () => {
    if (isClosed()) showResults();
  });
  input.addEventListener('keydown', event => {
    if (event.isComposing) return;
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault();
      const down = event.key === 'ArrowDown';
      const wasClosed = isClosed();
      if (wasClosed) showResults();
      if (wasClosed || activeIndex === -1) {
        setActive(down ? 0 : matches.length - 1, true);
      } else {
        const index = Math.max(0, Math.min(matches.length - 1, activeIndex + (down ? 1 : -1)));
        setActive(index, true);
      }
    } else if (event.key === 'Enter' && activeIndex !== -1) {
      event.preventDefault();
      matches[activeIndex].link.click();
    } else if (event.key === 'Escape' && !isClosed()) {
      event.preventDefault();
      closeResults();
    }
  });

  function closeOutside(event) {
    if (!search.contains(event.target) && !isClosed()) closeResults();
  }

  document.addEventListener('pointerdown', closeOutside);
  document.addEventListener('focusin', closeOutside);
  if (input.value.trim()) showResults();
}

const search = typeof document === 'undefined' ? null : document.querySelector('[data-miki-search]');
if (search) initializeReportSearch(search);
