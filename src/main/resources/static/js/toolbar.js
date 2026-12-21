'use strict';
// Toolbar overflow ("priority+"): when the toolbar is too narrow, its [data-overflow] items move,
// last first, into the menu behind the hamburger button until the rest fits. The brand, the Layer
// picker and the login area never move; if even they do not fit they are compacted instead.
// Items are moved, not copied, so their listeners and state stay intact. Every layout starts by
// putting them all back, so they return when there is room again or when an item appears or
// disappears (logging in shows the admin buttons, a layer with styles shows the Style picker, ...).

(() => {
  let toolbar, moreBtn, menu, items, observer, frame = 0;

  document.addEventListener('DOMContentLoaded', () => {
    toolbar = document.getElementById('toolbar');
    moreBtn = document.getElementById('toolbar-more-btn');
    menu = document.getElementById('toolbar-menu');
    // A comment marks each item's home, so it goes back to exactly where it came from.
    items = Array.from(toolbar.querySelectorAll('[data-overflow]')).map((el) => {
      const home = document.createComment('toolbar item');
      el.before(home);
      return { el, home };
    });

    moreBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      if (menu.classList.contains('hidden')) openMenu();
      else closeMenu();
    });
    document.addEventListener('click', (e) => {
      if (!menu.contains(e.target)) closeMenu();
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !menu.classList.contains('hidden')) {
        closeMenu();
        moreBtn.focus();
      }
    });
    // A button picked from the menu does its job and the menu closes; pickers stay open so the
    // choice can be seen.
    menu.addEventListener('click', (e) => {
      if (e.target.closest('button')) closeMenu();
    });
    window.addEventListener('resize', () => {
      closeMenu();
      schedule();
    });

    observer = new MutationObserver((records) => {
      if (records.some(changesLayout)) schedule();
    });
    observe();
    schedule();
  });

  /** Re-layout when items show/hide or their text changes (e.g. Go Offline / Go Online). */
  function observe() {
    const options = {
      subtree: true,
      childList: true,
      characterData: true,
      attributes: true,
      attributeFilter: ['class'],
      attributeOldValue: true,
    };
    observer.observe(toolbar, options);
    observer.observe(menu, options);
  }

  /**
   * Setting a class to what it already is (hiding something hidden, as a click anywhere does to the
   * search results) still reports a mutation; it changes nothing, so it must not cause a layout.
   */
  function changesLayout(record) {
    return record.type !== 'attributes' || record.target.getAttribute('class') !== record.oldValue;
  }

  function schedule() {
    if (frame) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      layout();
    });
  }

  function overflowing() {
    return toolbar.scrollWidth > toolbar.clientWidth + 1;
  }

  function layout() {
    // Our own moves and class changes must not trigger another layout.
    observer.disconnect();
    // Only items that left go back: re-inserting one that is in place takes its focus and closes
    // an open picker (the Style and Elevation dropdowns).
    for (const { el, home } of items) if (home.nextSibling !== el) home.after(el);
    toolbar.classList.remove('tb-tight');
    moreBtn.classList.add('hidden');
    if (overflowing()) {
      moreBtn.classList.remove('hidden');
      for (const { el } of [...items].reverse()) {
        if (!overflowing()) break;
        if (el.offsetWidth === 0) continue; // hidden items stay put; they take no room
        menu.prepend(el);
      }
      // Last resort, once nothing else can move: compact the parts that always stay (brand title,
      // "Layer" label, Layer picker width, user name) so Login/Logout stays on screen.
      if (overflowing()) toolbar.classList.add('tb-tight');
    }
    if (!menu.children.length) {
      moreBtn.classList.add('hidden');
      closeMenu();
    } else if (!menu.classList.contains('hidden')) {
      positionMenu();
    }
    observer.takeRecords();
    observe();
  }

  function openMenu() {
    menu.classList.remove('hidden');
    moreBtn.setAttribute('aria-expanded', 'true');
    moreBtn.classList.add('active');
    positionMenu();
  }

  function closeMenu() {
    if (!menu || menu.classList.contains('hidden')) return;
    menu.classList.add('hidden');
    moreBtn.setAttribute('aria-expanded', 'false');
    moreBtn.classList.remove('active');
  }

  /** Right-aligned under the hamburger button. */
  function positionMenu() {
    const r = moreBtn.getBoundingClientRect();
    menu.style.top = `${r.bottom + 6}px`;
    menu.style.right = `${Math.max(8, window.innerWidth - r.right)}px`;
  }
})();
