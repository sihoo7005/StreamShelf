(function () {
  if (window.__streamShelfCimeSaveMenu) return;
  window.__streamShelfCimeSaveMenu = true;
  let selected = null, selectedAt = 0;
  document.addEventListener('click', function (event) {
    const target = event.target instanceof Element ? event.target : null;
    if (!target || target.closest('.streamshelf-menu-save')) return;
    const button = target.closest('[data-kebab-button][data-rune-parent="VodItemView"],[data-kebab-button][data-rune-parent="ClipItemView"]');
    selected = null;
    const link = button && button.closest('a[href]');
    if (!link) return;
    try {
      const url = new URL(link.href, location.href);
      if (url.protocol === 'https:' && (url.hostname === 'ci.me' || url.hostname === 'www.ci.me') && /^\/(?:@[^/]+\/)?(?:vods|clips)\/[0-9]+\/?$/.test(url.pathname)) {
        selected = url.href; selectedAt = Date.now();
      }
    } catch (_) { }
  }, true);
  function attach() {
    if (!selected || Date.now() - selectedAt > 5000) return;
    document.querySelectorAll('[class*="action_sheet__"][class*="open__"] [class*="button_area__"]').forEach(function (menu) {
      if (menu.querySelector('.streamshelf-menu-save')) return;
      const template = menu.querySelector('[data-rune="ContextMenuButtonView"]');
      if (!template) return;
      const item = template.cloneNode(true), address = selected;
      const label = item.querySelector('[class*="label_wrap_"]');
      if (!label) return;
      item.classList.add('streamshelf-menu-save');
      item.removeAttribute('data-rune');
      item.setAttribute('role', 'button');
      item.setAttribute('tabindex', '0');
      label.textContent = 'StreamShelf에 저장';
      const svg = item.querySelector('svg');
      if (svg) {
        while (svg.firstChild) svg.removeChild(svg.firstChild);
        const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
        path.setAttribute('d', 'M11 3h2v10l3.5-3.5 1.4 1.4L12 17l-5.9-6.1 1.4-1.4L11 13V3zM4 18h16v2H4z');
        path.setAttribute('fill', 'currentColor');
        svg.appendChild(path);
      }
      item.addEventListener('click', function (event) {
        event.preventDefault(); event.stopPropagation();
        location.href = 'cafepocket-save://queue?url=' + encodeURIComponent(address);
      });
      menu.insertBefore(item, template);
    });
  }
  let timer;
  new MutationObserver(function () {
    if (!timer) timer = setTimeout(function () { timer = null; attach(); }, 100);
  }).observe(document.documentElement, {childList:true, subtree:true, attributes:true, attributeFilter:['class']});
})();
