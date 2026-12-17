(function () {
  if (window.__streamShelfChzzkSaveMenu) return;
  window.__streamShelfChzzkSaveMenu = true;
  let selected = null, moreButton = null;
  document.addEventListener('click', function (event) {
    const target = event.target instanceof Element ? event.target : null;
    if (!target || target.closest('.streamshelf-menu-save')) return;
    const more = target.closest('button[class*="_more_button_"]');
    selected = null; moreButton = null;
    if (!more) return;
    let card = more.parentElement, link = null;
    for (let i = 0; card && i < 6; i++, card = card.parentElement) {
      const links = card.querySelectorAll('a[href*="/video/"]');
      if (links.length === 1) { link = links[0]; break; }
    }
    if (!link) return;
    try {
      const url = new URL(link.href, location.href);
      if (url.protocol === 'https:' && (url.hostname === 'chzzk.naver.com' || url.hostname === 'm.chzzk.naver.com') && /^\/video\/[0-9]+\/?$/.test(url.pathname)) {
        selected = url.href; moreButton = more;
      }
    } catch (_) { }
  }, true);
  function attach() {
    if (!selected || !moreButton || !moreButton.isConnected) return;
    const mobile = document.querySelector('[class*="_dimmed_lqyf1_"] > [class*="_container_lqyf1_"]');
    const desktop = moreButton.parentElement && moreButton.parentElement.querySelector('[class*="_container_wkwqm_"]');
    const menu = mobile || desktop;
    if (!menu || !menu.getClientRects().length || menu.querySelector('.streamshelf-menu-save')) return;
    const template = menu.querySelector('button');
    if (!template) return;
    const button = template.cloneNode(true), address = selected;
    const icon = button.querySelector('svg');
    button.textContent = 'StreamShelf에 저장';
    if (icon) {
      const path = icon.querySelector('path');
      if (path) { path.setAttribute('d', 'M9 2h2v9l3-3 1.4 1.4L10 15 4.6 9.4 6 8l3 3V2zM3 16h14v2H3z'); path.setAttribute('fill', 'currentColor'); }
      button.prepend(icon);
    }
    button.classList.add('streamshelf-menu-save');
    button.addEventListener('click', function (event) {
      event.preventDefault(); event.stopPropagation();
      location.href = 'cafepocket-save://queue?url=' + encodeURIComponent(address);
    });
    menu.insertBefore(button, menu.firstChild);
  }
  let timer;
  new MutationObserver(function () {
    if (!timer) timer = setTimeout(function () { timer = null; attach(); }, 100);
  }).observe(document.documentElement, {childList:true, subtree:true});
})();
