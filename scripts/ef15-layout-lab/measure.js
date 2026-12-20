// Vaadin Element.executeJs, bound to the card. Only geometry leaves the browser.
const card = this, dialog = $0, header = $1;
return new Promise(resolve => {
  const snapshot = () => {
    if (!card.isConnected) { resolve('Форма закрыта до замера'); return; }
    const box = el => el?.getBoundingClientRect();
    const round = Math.round;
    const px = rect => rect ? round(rect.width) + ' × ' + round(rect.height) : '—';
    const overlay = dialog.$?.overlay || dialog.shadowRoot?.querySelector('vaadin-dialog-overlay')
      || card.closest('vaadin-dialog-overlay');
    const frame = box(overlay?.shadowRoot?.querySelector('[part~="overlay"]')) || box(overlay);
    const area = box(card);
    const items = [...header.querySelectorAll('vaadin-form-item')].filter(e => e.offsetWidth);
    const editors = items.map(i => i.querySelector(':scope > :not([slot="label"])')).filter(Boolean);
    const first = box(editors[0]);
    const second = editors.map(box).filter(r => r.top > first.top + 10).sort((a,b) => a.top-b.top)[0];
    const commands = [...card.querySelectorAll('.ipro-command-bar [data-cb-row] > vaadin-button')]
      .filter(el => el.offsetHeight && el.getBoundingClientRect().top < box(header).top);
    const grids = [...card.querySelectorAll('vaadin-grid')].filter(el => el.offsetHeight && !header.contains(el));
    const lines = [
      'Окно браузера ' + innerWidth + ' × ' + innerHeight + ' · диалог ' + px(frame) + ' · карточка ' + px(area),
      'Отступы слева / справа ' + (frame ? round(area.left-frame.left) + ' / ' + round(frame.right-area.right) : '—') +
      ' · начало ввода ' + (first && frame ? round(first.left-frame.left) : '—') +
      ' · шаг строк ' + (first && second ? round(second.top-first.top) : '—'),
      'Редакторы по порядку, px · ' + editors.map(e => px(box(e))).join(' · '),
      'Высота кнопок команд, px · ' + (commands.map(el => round(box(el).height)).join(' / ') || '—'),
      'Выход за ширину карточки / шапки, px · ' + (card.scrollWidth-card.clientWidth) + ' / ' + (header.scrollWidth-header.clientWidth)
    ];
    for (const grid of grids) {
      const gridBox = box(grid);
      const top = Math.max(gridBox.top, box(grid.shadowRoot?.querySelector('thead'))?.bottom || 0);
      const bottom = Math.min(gridBox.bottom, frame?.bottom ?? innerHeight, innerHeight);
      const rows = [...(grid.shadowRoot?.querySelectorAll('tbody#items tr') || [])]
        .map(box).filter(r => r.height > 0 && r.top >= top && r.bottom <= bottom);
      lines.push('Таблица ' + px(gridBox) + ' · от верха диалога ' + round(gridBox.top-(frame || area).top)
        + ' · целых строк в области Grid ' + rows.length);
    }
    resolve(lines.join(String.fromCharCode(10)));
  };
  document.fonts.ready.then(() => requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(() => {
    try { snapshot(); } catch (error) { resolve('Ошибка замера · ' + error.message); }
  }, 350))));
});
