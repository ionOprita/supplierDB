const storageKey = 'product-performance.columns.v1';

function readPreferences() {
  try {
    const saved = JSON.parse(window.localStorage.getItem(storageKey)) || {};
    const hidden = Array.isArray(saved.hidden) ? saved.hidden.filter(key => typeof key === 'string') : [];
    const widths = Object.entries(saved.widths || {}).filter(([, width]) => Number.isFinite(width));
    return {hidden: new Set(hidden), widths: new Map(widths)};
  } catch {
    return {hidden: new Set(), widths: new Map()};
  }
}

export function createPerformanceColumnControls({table, wrap, chooser, summary, groupsHost, reset, redraw}) {
  const {hidden, widths} = readPreferences();
  hidden.delete('period');
  const rendered = new Map();

  function save() {
    try {
      window.localStorage.setItem(storageKey, JSON.stringify({hidden: [...hidden], widths: Object.fromEntries(widths)}));
    } catch { /* The controls still work when browser storage is unavailable. */ }
  }

  function showGroups(groups) {
    groupsHost.replaceChildren();
    for (const group of groups) {
      const metrics = group.columns.filter(column => column.key !== 'period');
      if (!metrics.length) continue;
      const fieldset = document.createElement('fieldset');
      const legend = document.createElement('legend');
      legend.textContent = group.label;
      fieldset.appendChild(legend);
      for (const column of metrics) {
        const label = document.createElement('label');
        const input = document.createElement('input');
        input.type = 'checkbox';
        input.checked = !hidden.has(column.key);
        input.value = column.key;
        input.addEventListener('change', () => {
          if (input.checked) hidden.delete(column.key);
          else hidden.add(column.key);
          save();
          redraw();
        });
        label.append(input, document.createTextNode(column.label));
        fieldset.appendChild(label);
      }
      groupsHost.appendChild(fieldset);
    }
    chooser.hidden = false;
  }

  function maxWidth(key) {
    // Even a manually widened Period column must leave other metrics accessible on a phone.
    return key === 'period' && wrap.clientWidth ? Math.max(112, Math.min(640, Math.floor(wrap.clientWidth / 2))) : 640;
  }

  function updateWidths() {
    let total = 0;
    for (const [key, {col, handle, defaultWidth, min}] of rendered) {
      const max = maxWidth(key);
      const width = Math.max(min, Math.min(max, Math.round(widths.get(key) ?? defaultWidth)));
      if (col.style.width !== width + 'px') {
        col.style.width = width + 'px';
        handle.setAttribute('aria-valuenow', width);
        handle.setAttribute('aria-valuetext', width + ' pixels');
        if (key === 'period') table.style.setProperty('--pp-period-width', width + 'px');
      }
      if (handle.getAttribute('aria-valuemax') !== String(max)) handle.setAttribute('aria-valuemax', max);
      total += width;
    }
    if (rendered.size) table.style.width = total + 'px';
  }

  function addHandle(header, col, column, groupLabel) {
    const key = column.key;
    const min = key === 'period' ? 112 : 64;
    const defaultWidth = key === 'period' ? 192 : column.label.length > 13 ? 148 : 112;
    const handle = document.createElement('span');
    handle.className = 'pp-resize';
    handle.tabIndex = 0;
    handle.setAttribute('role', 'separator');
    handle.setAttribute('aria-orientation', 'vertical');
    handle.setAttribute('aria-label', 'Resize ' + groupLabel + ' · ' + column.label);
    handle.setAttribute('aria-valuemin', min);
    handle.title = 'Drag to resize, or use the left and right arrow keys';
    rendered.set(key, {col, handle, defaultWidth, min});
    header.appendChild(handle);

    function setWidth(value) {
      widths.set(key, Math.round(Math.max(min, Math.min(maxWidth(key), value))));
      updateWidths();
    }

    handle.addEventListener('keydown', event => {
      const current = Number(handle.getAttribute('aria-valuenow'));
      const step = event.shiftKey ? 32 : 8;
      const positions = {ArrowLeft: current - step, ArrowRight: current + step, Home: min, End: maxWidth(key)};
      if (!Object.hasOwn(positions, event.key)) return;
      event.preventDefault();
      setWidth(positions[event.key]);
      save();
    });
    let drag;
    handle.addEventListener('pointerdown', event => {
      if (event.button !== 0 || drag) return;
      event.preventDefault();
      handle.focus({preventScroll: true});
      drag = {id: event.pointerId, x: event.clientX, width: Number(handle.getAttribute('aria-valuenow'))};
      handle.setPointerCapture(event.pointerId);
    });
    handle.addEventListener('pointermove', event => {
      if (drag?.id === event.pointerId) setWidth(drag.width + event.clientX - drag.x);
    });
    handle.addEventListener('lostpointercapture', () => {
      if (!drag) return;
      drag = null;
      save();
    });
  }

  reset.addEventListener('click', () => {
    hidden.clear();
    widths.clear();
    save();
    for (const input of groupsHost.querySelectorAll('input')) input.checked = true;
    redraw();
  });
  document.addEventListener('click', event => {
    if (chooser.open && !chooser.contains(event.target)) chooser.open = false;
  });
  chooser.addEventListener('keydown', event => {
    if (event.key === 'Escape' && chooser.open) {
      chooser.open = false;
      summary.focus();
    }
  });
  new ResizeObserver(updateWidths).observe(wrap);

  return {showGroups, visible: key => !hidden.has(key), beginHeaders: () => rendered.clear(), addHandle, updateWidths};
}
