(function () {
  if (window.__streamShelfYoutubeSaveMenu) return;
  window.__streamShelfYoutubeSaveMenu = true;
  let selected = null;
  document.addEventListener('click', function (event) {
    const target = event.target instanceof Element ? event.target : null;
    if (!target || target.closest('.streamshelf-menu-save')) return;
    const menu = target.closest('.ytLockupMetadataViewModelMenuButton button-view-model,ytm-menu,ytm-menu-renderer');
    const card = menu && menu.closest('ytm-rich-item-renderer,yt-lockup-view-model,ytm-video-with-context-renderer,ytm-compact-video-renderer,ytm-playlist-video-renderer');
    selected = null;
    if (!card) return;
    for (const link of card.querySelectorAll('a[href]')) {
      try {
        const url = new URL(link.href, location.href), host = url.hostname.toLowerCase();
        if (url.protocol === 'https:' && (host === 'youtube.com' || host.endsWith('.youtube.com') || host === 'youtu.be') &&
            ((url.pathname === '/watch' && url.searchParams.has('v')) || /^\/shorts\/[^/]+/.test(url.pathname) || (host === 'youtu.be' && url.pathname.length > 1))) {
          selected = url.href;
          break;
        }
      } catch (_) { }
    }
  }, true);
  function attach() {
    if (!selected) return;
    document.querySelectorAll('bottom-sheet-container:not([hidden]) yt-list-view-model[role="menu"]').forEach(function (list) {
      if (list.querySelector('.streamshelf-menu-save')) return;
      const template = list.querySelector('yt-list-item-view-model');
      if (!template) return;
      const item = template.cloneNode(true);
      const title = item.querySelector('.ytListItemViewModelTitle');
      const button = item.querySelector('[role="menuitem"]');
      if (!title || !button) return;
      const address = selected;
      item.classList.add('streamshelf-menu-save');
      title.textContent = 'StreamShelf에 저장';
      const icon = item.querySelector('c3-icon');
      if (icon) {
        const path = icon.querySelector('path');
        if (path) path.setAttribute('d', 'M11 3h2v10l3.5-3.5 1.4 1.4L12 17l-5.9-6.1 1.4-1.4L11 13V3zM4 18h16v2H4z');
      }
      button.addEventListener('click', function (event) {
        event.preventDefault(); event.stopPropagation();
        location.href = 'cafepocket-save://queue?url=' + encodeURIComponent(address);
      });
      list.insertBefore(item, template);
    });
  }
  let timer;
  new MutationObserver(function () {
    if (!timer) timer = setTimeout(function () { timer = null; attach(); }, 100);
  }).observe(document.documentElement, {childList:true, subtree:true});
})();
