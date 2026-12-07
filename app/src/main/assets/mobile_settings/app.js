(function () {
  'use strict';

  var state = null;
  var activeCategory = null; // null = 主分级菜单首页，非空 = 对应子设置页 ID
  var cutePetTab = 'local'; // 'local' | 'store'
  var cutePetStoreDraftQuery = '';
  var lyricsImportTab = 'file'; // 'file' | 'url'
  var parsedImportSources = [];
  var parsedImportChecked = {};
  var parsedCollectionUrl = '';
  var logPreviewVisible = false;
  var logPreviewData = null;
  var toastTimer = null;
  var confirmCallback = null;
  var sseSource = null;
  var remoteToken = (function initToken() {
    try {
      var params = new URLSearchParams(window.location.search || '');
      var urlToken = (params.get('token') || '').trim();
      if (urlToken) {
        sessionStorage.setItem('xiaoou_remote_token', urlToken);
        return urlToken;
      }
      return (sessionStorage.getItem('xiaoou_remote_token') || '').trim();
    } catch (_) {
      return '';
    }
  })();

  function apiUrl(path) {
    if (!remoteToken) return path;
    return path + (path.indexOf('?') >= 0 ? '&' : '?') + 'token=' + encodeURIComponent(remoteToken);
  }

  function authHeaders(extra) {
    var headers = {};
    if (remoteToken) headers['X-XiaoOu-Token'] = remoteToken;
    if (extra) {
      Object.keys(extra).forEach(function (k) { headers[k] = extra[k]; });
    }
    return headers;
  }

  function handleAuthFailure(resStatus) {
    if (resStatus !== 401) return false;
    var entered = window.prompt('请输入车机端展示的访问口令（或重新扫描车机二维码）：', remoteToken || '');
    if (entered && entered.trim()) {
      remoteToken = entered.trim();
      try { sessionStorage.setItem('xiaoou_remote_token', remoteToken); } catch (_) {}
      fetchState().then(function () { connectSse(); });
    } else {
      showToast('访问口令无效，请重新扫描车机二维码');
    }
    return true;
  }

  var MENU_ICONS = {
    WELCOME: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 10.5 12 3l9 7.5"/><path d="M5 10v10h14V10"/></svg>',
    XIAOOU_SCREEN: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8M12 16v4"/></svg>',
    CUTE_PET: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="11" cy="4" r="2"/><circle cx="18" cy="8" r="2"/><circle cx="20" cy="16" r="2"/><path d="M9 10a5 5 0 0 1 5 5v3.5a3.5 3.5 0 0 1-6.84 1.045Q6.52 17.48 4.46 16.84A3.5 3.5 0 0 1 5.5 10Z"/></svg>',
    WEATHER_SERVICE: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M17.5 19H9a7 7 0 1 1 6.71-9h1.79a4.5 4.5 0 1 1 0 9Z"/></svg>',
    LYRICS_SETTINGS: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>',
    FULLSCREEN_LYRICS: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M4 7V4h3M20 7V4h-3M4 17v3h3M20 17v3h-3"/><path d="M9 15V9l6-1v6"/></svg>',
    SMART_SCENE: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12 3 1.9 5.8L20 10.5l-5.1 3.7 1.9 5.8L12 16.5 7.2 20l1.9-5.8L4 10.5l6.1-1.7Z"/></svg>',
    QUICK_CONTROL: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="4" y1="21" x2="4" y2="14"/><line x1="4" y1="10" x2="4" y2="3"/><line x1="12" y1="21" x2="12" y2="12"/><line x1="12" y1="8" x2="12" y2="3"/><line x1="20" y1="21" x2="20" y2="16"/><line x1="20" y1="12" x2="20" y2="3"/><line x1="1" y1="14" x2="7" y2="14"/><line x1="9" y1="8" x2="15" y2="8"/><line x1="17" y1="16" x2="23" y2="16"/></svg>',
    SERVICE_SETTINGS: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1Z"/></svg>'
  };

  function el(id) {
    return document.getElementById(id);
  }

  function esc(str) {
    if (str === null || str === undefined) return '';
    return String(str)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function showToast(msg) {
    if (!msg) return;
    var toast = el('toast');
    el('toast-text').textContent = msg;
    toast.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () {
      toast.classList.add('hidden');
    }, 2600);
  }

  function openConfirm(title, desc, onOk) {
    el('confirm-title').textContent = title;
    el('confirm-desc').textContent = desc;
    confirmCallback = onOk;
    el('confirm-modal').classList.remove('hidden');
  }

  function closeConfirm() {
    confirmCallback = null;
    el('confirm-modal').classList.add('hidden');
  }

  function apiAction(payload, silentToast) {
    return fetch('/api/action', {
      method: 'POST',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(payload)
    })
      .then(function (r) {
        if (r.status === 401) handleAuthFailure(401);
        return r.json();
      })
      .then(function (res) {
        if (!silentToast && res && res.message) {
          showToast(res.message);
        }
        return fetchState().then(function () { return res; });
      })
      .catch(function (err) {
        showToast('请求失败: ' + (err.message || '网络异常'));
        throw err;
      });
  }

  function fetchState() {
    return fetch('/api/state', {
      cache: 'no-store',
      headers: authHeaders()
    })
      .then(function (r) {
        if (r.status === 401) {
          handleAuthFailure(401);
          throw new Error('Unauthorized');
        }
        return r.json();
      })
      .then(function (data) {
        state = data;
        render();
        return data;
      });
  }

  function connectSse() {
    if (sseSource) {
      try { sseSource.close(); } catch (_) {}
    }
    var dot = el('sse-dot');
    var label = el('sse-label');

    if (typeof EventSource === 'undefined') {
      dot.className = 'dot dot-blue';
      label.textContent = '已连接车机';
      setInterval(fetchState, 4000);
      return;
    }

    sseSource = new EventSource(apiUrl('/api/events'));
    sseSource.onopen = function () {
      dot.className = 'dot dot-green';
      label.textContent = '已连接车机 · 实时同步';
    };
    sseSource.addEventListener('state', function () {
      // 若用户正在输入文本框，避免打断当前输入框焦点，但仍更新状态徽章
      var activeTag = document.activeElement && document.activeElement.tagName;
      if (activeTag === 'INPUT' || activeTag === 'TEXTAREA') {
        fetch('/api/state', { cache: 'no-store', headers: authHeaders() })
          .then(function (r) { return r.json(); })
          .then(function (data) {
            state = data;
            renderTopBar();
          });
      } else {
        fetchState();
      }
    });
    sseSource.onerror = function () {
      dot.className = 'dot dot-amber';
      label.textContent = '重连车机中，请保持同一网络...';
    };
  }

  function render() {
    if (!state) return;
    renderTopBar();
    renderNavigation();
    if (!activeCategory) {
      el('view-home').classList.remove('hidden');
      el('view-detail').classList.add('hidden');
      renderHome();
    } else {
      el('view-home').classList.add('hidden');
      el('view-detail').classList.remove('hidden');
      renderDetail(activeCategory);
    }
  }

  function renderTopBar() {
    var st = state.status || {};
    var pillProj = el('pill-proj');
    pillProj.textContent = st.isProjecting ? '投屏中' : '未投屏';
    pillProj.className = 'pill ' + (st.isProjecting ? 'pill-green' : 'pill-gray');

    el('pill-sources').textContent = '歌词源: ' + (st.enabledSourcesCount || 0) + ' 项启用';

    var pillWeather = el('pill-weather');
    var isQw = st.weatherProvider === 'qweather';
    pillWeather.textContent = isQw ? '天气: 和风高精度' : '天气: Open-Meteo';
    pillWeather.className = 'pill ' + (isQw ? 'pill-green' : 'pill-gray');

    var pillMusic = el('pill-music');
    pillMusic.textContent = st.currentMusicTitle ? st.currentMusicTitle : '未播放音乐';
    pillMusic.className = 'pill ' + (st.currentMusicTitle ? 'pill-blue' : 'pill-inset');
  }

  function renderNavigation() {
    var subnav = el('subnav-bar');
    if (!activeCategory) {
      subnav.classList.add('hidden');
      return;
    }
    subnav.classList.remove('hidden');
    var menus = state.menus || [];
    var currentMenu = null;
    for (var i = 0; i < menus.length; i++) {
      if (menus[i].id === activeCategory) {
        currentMenu = menus[i];
        break;
      }
    }
    el('subnav-title').textContent = currentMenu ? currentMenu.title : activeCategory;
    el('subnav-subtitle').textContent = currentMenu ? currentMenu.subtitle : '';

    var stripHtml = '';
    for (var j = 0; j < menus.length; j++) {
      var m = menus[j];
      stripHtml += '<button type="button" class="strip-chip' + (m.id === activeCategory ? ' active' : '') +
        '" data-goto-cat="' + esc(m.id) + '">' + esc(m.title) + '</button>';
    }
    var strip = el('subnav-strip');
    strip.innerHTML = stripHtml;
    var chips = strip.querySelectorAll('[data-goto-cat]');
    chips.forEach(function (btn) {
      btn.addEventListener('click', function () {
        activeCategory = btn.getAttribute('data-goto-cat');
        render();
        window.scrollTo({ top: 0, behavior: 'smooth' });
      });
    });
  }

  function renderHome() {
    var isProj = !!(state.xiaoou && state.xiaoou.isProjecting);
    var heroCard = el('home-proj-card');
    heroCard.classList.toggle('active-border', isProj);
    el('home-proj-icon-wrap').classList.toggle('active', isProj);
    var badge = el('home-proj-badge');
    badge.textContent = isProj ? '投屏中' : '已暂停';
    badge.className = 'mini-badge ' + (isProj ? 'green' : '');
    el('switch-home-proj').setAttribute('aria-checked', String(isProj));

    var menus = state.menus || [];
    var html = '';
    for (var i = 0; i < menus.length; i++) {
      var m = menus[i];
      var extraBadge = '';
      if (m.id === 'FULLSCREEN_LYRICS') {
        var on = !!(state.lyrics && state.lyrics.masterEnabled);
        extraBadge = '<span class="mini-badge ' + (on ? 'blue' : '') + '">' + (on ? '已开启' : '已关闭') + '</span>';
      } else if (m.id === 'CUTE_PET') {
        var petCount = (state.cutePet && state.cutePet.presets ? state.cutePet.presets.length : 0);
        extraBadge = '<span class="mini-badge">' + petCount + ' 个预设</span>';
      } else if (m.id === 'SERVICE_SETTINGS') {
        var logOn = !!(state.service && state.service.debugLogEnabled);
        extraBadge = logOn ? '<span class="mini-badge green">日志开启</span>' : '<span class="menu-index">0' + esc(m.index) + '</span>';
      } else {
        extraBadge = '<span class="menu-index">0' + esc(m.index) + '</span>';
      }

      html += '<button type="button" class="menu-card" data-menu-id="' + esc(m.id) + '">' +
        '<div class="menu-card-head">' +
          '<div class="menu-icon">' + (MENU_ICONS[m.id] || '') + '</div>' +
          extraBadge +
        '</div>' +
        '<div class="menu-title">' + esc(m.title) + '</div>' +
        '<div class="menu-subtitle">' + esc(m.subtitle) + '</div>' +
      '</button>';
    }
    var grid = el('main-menu-grid');
    grid.innerHTML = html;
    grid.querySelectorAll('[data-menu-id]').forEach(function (card) {
      card.addEventListener('click', function () {
        activeCategory = card.getAttribute('data-menu-id');
        render();
        window.scrollTo({ top: 0, behavior: 'smooth' });
      });
    });
  }

  function renderSwitchHtml(id, checked) {
    return '<button type="button" class="neu-switch" id="' + esc(id) + '" role="switch" aria-checked="' + String(!!checked) + '">' +
      '<span class="neu-switch-thumb"><span class="neu-switch-dot"></span></span>' +
      '</button>';
  }

  function renderSliderHtml(id, label, desc, value, min, max, step, defVal, unit) {
    var isDefault = Number(value) === Number(defVal);
    return '<div class="neu-card">' +
      '<div class="slider-head">' +
        '<div>' +
          '<div class="row-title-wrap">' +
            '<span class="card-title">' + esc(label) + '</span>' +
            '<span class="mini-badge ' + (isDefault ? 'green' : '') + '">' + (isDefault ? '居中默认值' : '已自定义') + '</span>' +
          '</div>' +
          '<div class="card-desc">' + esc(desc) + '</div>' +
        '</div>' +
        '<div class="neu-inset slider-val-pill" id="' + esc(id) + '-val">' + esc(value) + esc(unit) + '</div>' +
      '</div>' +
      '<div class="slider-controls">' +
        '<button type="button" class="neu-btn step-btn" data-step-for="' + esc(id) + '" data-delta="-' + step + '">−</button>' +
        '<div class="slider-track-wrap">' +
          '<div class="slider-center-tick"></div>' +
          '<input type="range" class="neu-range" id="' + esc(id) + '" min="' + min + '" max="' + max + '" step="' + step + '" value="' + value + '" data-default="' + defVal + '" data-unit="' + esc(unit) + '" />' +
        '</div>' +
        '<button type="button" class="neu-btn step-btn" data-step-for="' + esc(id) + '" data-delta="' + step + '">+</button>' +
      '</div>' +
    '</div>';
  }

  function bindSlider(id, onCommit) {
    var input = el(id);
    if (!input) return;
    var valPill = el(id + '-val');
    var unit = input.getAttribute('data-unit') || '';
    var min = Number(input.min);
    var max = Number(input.max);

    input.addEventListener('input', function () {
      if (valPill) valPill.textContent = input.value + unit;
    });
    input.addEventListener('change', function () {
      onCommit(Number(input.value));
    });
    input.addEventListener('dblclick', function () {
      var def = Number(input.getAttribute('data-default'));
      input.value = def;
      if (valPill) valPill.textContent = def + unit;
      onCommit(def);
    });

    document.querySelectorAll('[data-step-for="' + id + '"]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var delta = Number(btn.getAttribute('data-delta'));
        var next = Math.max(min, Math.min(max, Number(input.value) + delta));
        input.value = next;
        if (valPill) valPill.textContent = next + unit;
        onCommit(next);
      });
    });
  }

  function renderDetail(cat) {
    var container = el('detail-container');
    if (cat === 'WELCOME') renderWelcomePage(container);
    else if (cat === 'XIAOOU_SCREEN') renderXiaoOuPage(container);
    else if (cat === 'CUTE_PET') renderCutePetPage(container);
    else if (cat === 'WEATHER_SERVICE') renderWeatherPage(container);
    else if (cat === 'LYRICS_SETTINGS') renderLyricsPage(container);
    else if (cat === 'FULLSCREEN_LYRICS') renderFullscreenLyricsPage(container);
    else if (cat === 'SMART_SCENE') renderSmartScenePage(container);
    else if (cat === 'QUICK_CONTROL') renderQuickControlPage(container);
    else if (cat === 'SERVICE_SETTINGS') renderServicePage(container);
  }

  // ==================== 1. 欢迎页 ====================
  function renderWelcomePage(container) {
    var perms = (state.welcome && state.welcome.permissions) || [];
    var grantedCount = perms.filter(function (p) { return p.granted; }).length;
    var html = '<div class="stack">' +
      '<div class="neu-card active-border">' +
        '<div class="card-title">小欧屏 · 智享座舱伴侣</div>' +
        '<div class="card-desc">专为长安欧尚 Z6 系列配备小欧屏车型打造，开源免费。手机端与车机实时双向同步配置。</div>' +
        '<div class="neu-inset" style="padding:10px 12px;margin-top:10px;font-size:12px;font-weight:700;color:var(--accent-blue);">' +
          '“ 科技不应该是高高在上的，科技应该服务每一个人！ ”' +
        '</div>' +
      '</div>' +
      '<div class="section-header">' +
        '<div class="section-accent"></div>' +
        '<span class="section-title">车机核心权限状态 (' + grantedCount + '/' + perms.length + ')</span>' +
        '<span class="section-hint">请在车机端完成授权</span>' +
      '</div>';

    perms.forEach(function (p) {
      html += '<div class="neu-card">' +
        '<div class="card-header">' +
          '<div class="row-title-wrap">' +
            '<span class="card-title">' + esc(p.name) + '</span>' +
            '<span class="mini-badge">' + esc(p.badge) + '</span>' +
          '</div>' +
          '<span class="pill ' + (p.granted ? 'pill-green' : 'pill-amber') + '">' + (p.granted ? '已开启' : '未开启') + '</span>' +
        '</div>' +
        '<div class="card-desc">' + esc(p.desc) + '</div>' +
      '</div>';
    });
    html += '</div>';
    container.innerHTML = html;
  }

  // ==================== 2. 小欧屏设置 ====================
  function renderXiaoOuPage(container) {
    var x = state.xiaoou || {};
    var positions = x.miniGearPositions || [];
    var slots = x.slotOptions || [];

    var modelLabel = x.vehicleModelLabel || '自动识别中';
    var modelPillClass = x.isIceVehicle ? 'pill-amber' : (x.vehicleModelType === 'IDD_PHEV' ? 'pill-blue' : 'pill-gray');

    var html = '<div class="stack">' +
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<span class="card-title">当前识别车型</span>' +
          '<span class="pill ' + modelPillClass + '">' + esc(modelLabel) + '</span>' +
        '</div>' +
        '<div class="card-desc">' + (x.isIceVehicle ? '纯油车模式：已屏蔽高压混动模块，仅显示发动机转速、车速、12V蓄电池等油车数据' : '新能源/混动模式：支持纯电/混动双驱转速、整车功率与能量回收等全量模块') + '</div>' +
      '</div>' +
      renderSwitchCard('xo-proj', '开启小欧屏投屏', '向小欧副屏无线投屏时钟、天气及流动歌词', x.isProjecting) +
      renderSwitchCard('xo-avatar', '显示小欧形象', '开启后 C 区锁定展示 3D 动态小欧，全屏歌词自动避让', x.showAvatar) +
      renderSwitchCard('xo-glass', '时钟液态玻璃', '为小欧屏数字时钟启用流体毛玻璃折射效果', x.liquidGlassClock) +
      renderSwitchCard('xo-gear', '微型档位悬浮', '悬浮显示 P/R/N/D 实时档位指示胶囊', x.miniGearFloat) +
      '<div class="neu-card">' +
        '<div class="card-title">微型档位停靠位置</div>' +
        '<div class="card-desc">选择副屏 5 大停靠位置，点击即时同步至小欧屏</div>' +
        '<div class="choice-grid">' +
          positions.map(function (pos) {
            var active = pos.id === x.miniGearPosition;
            return '<button type="button" class="choice-btn' + (active ? ' active' : '') + '" data-gear-pos="' + pos.id + '">' +
              '<span class="choice-title">' + esc(pos.shortName) + '</span>' +
              '<span class="choice-sub">' + (active ? '当前停靠' : '点击切换') + '</span>' +
            '</button>';
          }).join('') +
        '</div>' +
      '</div>' +
      '<div class="neu-card">' +
        '<div class="card-title">A 区域模块配置 (左侧)</div>' +
        '<div class="card-desc">自定义小欧屏左侧显示模块</div>' +
        '<div class="choice-grid choice-grid-3">' +
          slots.map(function (s) {
            var active = s.id === x.slotA;
            return '<button type="button" class="choice-btn' + (active ? ' active' : '') + '" data-slot-a="' + esc(s.id) + '">' +
              '<span class="choice-title">' + esc(s.title) + '</span>' +
              '<span class="choice-sub">' + (active ? '已选用' : '切换') + '</span>' +
            '</button>';
          }).join('') +
        '</div>' +
      '</div>' +
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<span class="card-title">C 区域模块配置 (右侧)</span>' +
          (x.showAvatar ? '<span class="pill pill-amber">3D小欧占用中</span>' : '') +
        '</div>' +
        '<div class="card-desc">' + (x.showAvatar ? '已开启显示小欧形象，关闭后可自由配置 C 区模块' : '自定义小欧屏右侧显示模块') + '</div>' +
        '<div class="choice-grid choice-grid-3">' +
          slots.map(function (s) {
            var active = !x.showAvatar && s.id === x.slotC;
            return '<button type="button" class="choice-btn' + (active ? ' active' : '') + '" data-slot-c="' + esc(s.id) + '"' + (x.showAvatar ? ' disabled' : '') + '>' +
              '<span class="choice-title">' + esc(s.title) + '</span>' +
              '<span class="choice-sub">' + (active ? '已选用' : '切换') + '</span>' +
            '</button>';
          }).join('') +
        '</div>' +
      '</div>' +
      renderSwitchCard('xo-gear-color', '🧪 微型档位实时背景自适应', '根据所在位置底层背景动态计算折射色温与高对比反色', x.miniGearRealtimeColorCalc) +
    '</div>';

    container.innerHTML = html;

    bindSwitch('xo-proj', function (v) { apiAction({ action: 'toggleProjection', enabled: v }); });
    bindSwitch('xo-avatar', function (v) { apiAction({ action: 'toggleShowAvatar', enabled: v }); });
    bindSwitch('xo-glass', function (v) { apiAction({ action: 'toggleLiquidGlass', enabled: v }); });
    bindSwitch('xo-gear', function (v) { apiAction({ action: 'toggleMiniGear', enabled: v }); });
    bindSwitch('xo-gear-color', function (v) { apiAction({ action: 'toggleMiniGearRealtimeColorCalc', enabled: v }); });

    container.querySelectorAll('[data-gear-pos]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({ action: 'setMiniGearPosition', position: Number(btn.getAttribute('data-gear-pos')) });
      });
    });
    container.querySelectorAll('[data-slot-a]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({ action: 'setSlotA', slotId: btn.getAttribute('data-slot-a') });
      });
    });
    container.querySelectorAll('[data-slot-c]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({ action: 'setSlotC', slotId: btn.getAttribute('data-slot-c') });
      });
    });
  }

  // ==================== 3. 萌宠设置 (双 Tab：我的萌宠 + 萌宠商店) ====================
  function renderCutePetPage(container) {
    var cp = state.cutePet || {};
    var presets = cp.presets || [];
    var selectedId = cp.selectedPetId || '';
    var store = cp.store || {};
    var storeTotalLabel = store.total > 0 ? (' (' + store.total + ')') : '';

    var html = '<div class="stack">' +
      '<div class="neu-inset tab-bar">' +
        '<button type="button" class="tab-btn' + (cutePetTab === 'local' ? ' active' : '') + '" data-pet-tab="local">我的萌宠 (' + presets.length + ')</button>' +
        '<button type="button" class="tab-btn' + (cutePetTab === 'store' ? ' active' : '') + '" data-pet-tab="store">萌宠商店' + storeTotalLabel + '</button>' +
      '</div>';

    if (cutePetTab === 'local') {
      html += '<div class="neu-card active-border">' +
        '<div class="card-title">上传并导入萌宠动画包 (.zip)</div>' +
        '<div class="card-desc">安装包已移除内置素材，可在「萌宠商店」一键下载，或从手机选择包含 idle.pag / music_*.pag / listen_*.pag 的 ZIP 包导入。</div>' +
        '<div class="neu-inset upload-zone" style="margin-top:10px;">' +
          '<input type="file" id="pet-file-input" accept=".zip,application/zip,application/x-zip-compressed" class="hidden" />' +
          '<button type="button" class="neu-btn neu-btn-primary" id="btn-pick-pet-zip">选择手机中的萌宠包 (.zip)</button>' +
          '<div class="form-hint" id="pet-upload-status">支持根目录或单层文件夹嵌套的 PAG 动画 ZIP 包</div>' +
          '<div class="neu-inset progress-wrap hidden" id="pet-progress-wrap"><div class="progress-bar" id="pet-progress-bar"></div></div>' +
        '</div>' +
      '</div>' +
      '<div class="section-header">' +
        '<div class="section-accent"></div>' +
        '<span class="section-title">已安装萌宠 (' + presets.length + ')</span>' +
        '<span class="section-hint">点击卡片立即切换</span>' +
      '</div>';

      if (presets.length === 0) {
        html += '<div class="neu-card" style="text-align:center;padding:24px 16px;">' +
          '<div class="card-title">暂无本地萌宠预设</div>' +
          '<div class="card-desc" style="margin-top:6px;">前往「萌宠商店」挑选喜欢的萌宠一键下载并启用，或上方导入本地 ZIP 包。</div>' +
          '<div style="margin-top:12px;">' +
            '<button type="button" class="neu-btn neu-btn-primary" id="btn-goto-pet-store">打开萌宠商店</button>' +
          '</div>' +
        '</div>';
      } else {
        html += '<div class="pet-grid">';
        presets.forEach(function (pet) {
          var isSelected = pet.id === selectedId;
          var thumbHtml = pet.hasPreview
            ? '<img src="' + apiUrl('/api/pet/preview?id=' + encodeURIComponent(pet.id)) + '" alt="' + esc(pet.name) + '" />'
            : '<span style="color:#94A3B8;font-size:12px;font-weight:700;">PAG</span>';
          var sourceBadge = pet.storeItemId ? '<span class="mini-badge green">商店</span>' : '<span class="mini-badge blue">导入</span>';

          html += '<div class="neu-card pet-card' + (isSelected ? ' active-border' : '') + '" data-select-pet="' + esc(pet.id) + '">' +
            '<div class="pet-thumb">' + thumbHtml + '</div>' +
            '<div class="pet-info">' +
              '<div class="row-title-wrap">' +
                '<span class="card-title">' + esc(pet.name) + '</span>' +
                sourceBadge +
              '</div>' +
              '<div class="status-pills">' +
                '<span class="pill pill-green">待机</span>' +
                '<span class="pill ' + (pet.supportsMusic ? 'pill-green' : 'pill-gray') + '">听歌</span>' +
                '<span class="pill ' + (pet.supportsListen ? 'pill-green' : 'pill-gray') + '">聆听</span>' +
              '</div>' +
              '<div class="pet-actions-row">' +
                '<span style="font-size:11px;font-weight:700;color:' + (isSelected ? 'var(--accent-blue)' : 'var(--text-muted)') + ';">' +
                  (isSelected ? '✓ 当前使用中' : '点击切换') +
                '</span>' +
                '<button type="button" class="neu-btn neu-btn-sm neu-btn-danger" data-delete-pet="' + esc(pet.id) + '" data-pet-name="' + esc(pet.name) + '">删除</button>' +
              '</div>' +
            '</div>' +
          '</div>';
        });
        html += '</div>';
      }

      html += '</div>';
      container.innerHTML = html;

      var fileInput = el('pet-file-input');
      el('btn-pick-pet-zip').addEventListener('click', function () {
        fileInput.click();
      });
      fileInput.addEventListener('change', function () {
        if (!fileInput.files || !fileInput.files.length) return;
        var file = fileInput.files[0];
        uploadPetZip(file);
        fileInput.value = '';
      });

      var gotoStoreBtn = el('btn-goto-pet-store');
      if (gotoStoreBtn) {
        gotoStoreBtn.addEventListener('click', function () {
          cutePetTab = 'store';
          if (!store.hasLoadedOnce && !store.isLoading) {
            apiAction({ action: 'refreshCutePetStore', query: cutePetStoreDraftQuery }, true);
          } else {
            render();
          }
        });
      }

      container.querySelectorAll('[data-select-pet]').forEach(function (card) {
        card.addEventListener('click', function (e) {
          if (e.target.closest('[data-delete-pet]')) return;
          apiAction({ action: 'selectCutePet', petId: card.getAttribute('data-select-pet') });
        });
      });

      container.querySelectorAll('[data-delete-pet]').forEach(function (btn) {
        btn.addEventListener('click', function (e) {
          e.stopPropagation();
          var id = btn.getAttribute('data-delete-pet');
          var name = btn.getAttribute('data-pet-name');
          openConfirm('删除萌宠预设', '确定要删除「' + name + '」吗？车机本地 PAG 动画文件将被一并清除。', function () {
            apiAction({ action: 'deleteCutePet', petId: id });
          });
        });
      });
    } else {
      // 萌宠商店 Tab
      if (!store.hasLoadedOnce && !store.isLoading) {
        setTimeout(function () {
          apiAction({ action: 'refreshCutePetStore', query: cutePetStoreDraftQuery }, true);
        }, 0);
      }

      var storeItems = store.items || [];
      var activeItemId = store.activeItemId;
      var activePhase = store.activePhase || 'IDLE';
      var dlProgress = store.downloadProgress || 0;
      var isBusy = activeItemId !== null && activeItemId !== undefined && activePhase !== 'IDLE';
      var queryVal = cutePetStoreDraftQuery || store.searchQuery || '';

      html += '<div class="neu-card">' +
        '<div class="card-title">官网萌宠商店</div>' +
        '<div class="card-desc">车机端直接向官网拉取萌宠包并签名下载，完成后自动导入并设为当前萌宠。</div>' +
        '<div class="input-row">' +
          '<input type="text" class="input-box" id="pet-store-search" placeholder="搜索萌宠名称、作者或标签..." value="' + esc(queryVal) + '" />' +
          '<button type="button" class="neu-btn neu-btn-sm neu-btn-primary" id="btn-pet-store-search"' + (store.isLoading ? ' disabled' : '') + '>搜索</button>' +
          '<button type="button" class="neu-btn neu-btn-sm" id="btn-pet-store-refresh"' + (store.isLoading ? ' disabled' : '') + '>刷新</button>' +
        '</div>' +
      '</div>';

      if (store.errorMessage) {
        html += '<div class="neu-card" style="border-color:#FCA5A5;">' +
          '<div class="card-row">' +
            '<span style="font-size:12px;color:#DC2626;font-weight:700;">' + esc(store.errorMessage) + '</span>' +
            '<button type="button" class="neu-btn neu-btn-sm" id="btn-pet-store-retry">重试</button>' +
          '</div>' +
        '</div>';
      }

      if (store.isLoading && storeItems.length === 0) {
        html += '<div class="neu-card" style="text-align:center;padding:24px;">' +
          '<div class="card-desc">正在拉取官网萌宠商店...</div>' +
        '</div>';
      } else if (storeItems.length === 0 && !store.errorMessage) {
        html += '<div class="neu-card" style="text-align:center;padding:24px;">' +
          '<div class="card-desc">' + (store.searchQuery ? '未找到匹配的萌宠资源' : '官网萌宠商店暂未上架资源') + '</div>' +
        '</div>';
      } else {
        html += '<div class="pet-grid">';
        storeItems.forEach(function (item) {
          var installedPreset = null;
          for (var k = 0; k < presets.length; k++) {
            var p = presets[k];
            if ((p.storeItemId && p.storeItemId === item.id) ||
                (p.name && item.title && p.name.toLowerCase() === item.title.toLowerCase())) {
              installedPreset = p;
              break;
            }
          }
          var isSelected = installedPreset && installedPreset.id === selectedId;
          var isThisActive = isBusy && activeItemId === item.id;
          var thumbHtml = item.previewUrl
            ? '<img src="' + esc(item.previewUrl) + '" alt="' + esc(item.title) + '" />'
            : '<span style="color:#94A3B8;font-size:12px;font-weight:700;">PAG</span>';

          var badgeHtml = '';
          if (installedPreset) {
            badgeHtml = '<span class="mini-badge green">已安装</span>';
          } else if (item.isCloudOnly) {
            badgeHtml = '<span class="mini-badge amber">' + esc(item.cloudProvider || '网盘') + '</span>';
          }

          var metaArr = [];
          if (item.author) metaArr.push(item.author);
          if (item.fileSize) metaArr.push(item.fileSize);
          if (item.version) metaArr.push('v' + item.version);

          html += '<div class="neu-card pet-card' + (isSelected ? ' active-border' : '') + '" style="cursor:default;">' +
            '<div class="pet-thumb">' + thumbHtml + '</div>' +
            '<div class="pet-info">' +
              '<div class="row-title-wrap">' +
                '<span class="card-title">' + esc(item.title) + '</span>' +
                badgeHtml +
              '</div>' +
              (metaArr.length ? '<div class="card-desc" style="margin-top:0;">' + esc(metaArr.join(' · ')) + '</div>' : '') +
              (item.description ? '<div class="form-hint" style="margin-top:0;">' + esc(item.description) + '</div>' : '');

          if (isThisActive) {
            var phaseText = '正在申请凭证...';
            var pctWidth = 10;
            if (activePhase === 'DOWNLOADING') {
              phaseText = '正在下载: ' + dlProgress + '%';
              pctWidth = Math.max(5, dlProgress);
            } else if (activePhase === 'IMPORTING') {
              phaseText = '下载完成，正在校验并导入...';
              pctWidth = 100;
            }
            html += '<div class="form-hint" style="color:var(--accent-blue);font-weight:700;">' + phaseText + '</div>' +
              '<div class="neu-inset progress-wrap"><div class="progress-bar" style="width:' + pctWidth + '%;"></div></div>';
          } else {
            html += '<div class="pet-actions-row">' +
              '<span style="font-size:11px;color:var(--text-muted);">' +
                (item.downloads > 0 ? ('下载 ' + item.downloads + ' 次') : '官网精选') +
              '</span>' +
              '<div style="display:flex;gap:6px;align-items:center;">';

            if (item.isCloudOnly) {
              html += '<button type="button" class="neu-btn neu-btn-sm" data-store-cloud="' + item.id + '">网盘资源</button>';
            } else if (installedPreset) {
              if (item.version && installedPreset.storeVersion && item.version !== installedPreset.storeVersion && item.hasFile) {
                html += '<button type="button" class="neu-btn neu-btn-sm" data-store-download="' + item.id + '"' + (isBusy ? ' disabled' : '') + '>更新 v' + esc(item.version) + '</button>';
              }
              if (isSelected) {
                html += '<span style="font-size:11px;font-weight:700;color:var(--accent-blue);">✓ 当前使用中</span>';
              } else {
                html += '<button type="button" class="neu-btn neu-btn-sm neu-btn-primary" data-select-installed="' + esc(installedPreset.id) + '">切换启用</button>';
              }
            } else {
              html += '<button type="button" class="neu-btn neu-btn-sm neu-btn-primary" data-store-download="' + item.id + '"' + (isBusy ? ' disabled' : '') + '>下载并启用</button>';
            }

            html += '</div></div>';
          }

          html += '</div></div>';
        });
        html += '</div>';

        html += '<div class="neu-card" style="padding:11px 14px;">' +
          '<div class="card-row">' +
            '<span class="card-desc" style="margin-top:0;">第 ' + (store.page || 1) + ' / ' + (store.totalPages || 1) + ' 页 · 共 ' + (store.total || storeItems.length) + ' 个</span>' +
            (store.hasMore
              ? '<button type="button" class="neu-btn neu-btn-sm neu-btn-primary" id="btn-pet-store-more"' + (store.isLoadingMore ? ' disabled' : '') + '>' + (store.isLoadingMore ? '加载中...' : '加载更多') + '</button>'
              : '<span class="form-hint" style="margin-top:0;">已加载全部</span>') +
          '</div>' +
        '</div>';
      }

      html += '</div>';
      container.innerHTML = html;

      var searchInput = el('pet-store-search');
      if (searchInput) {
        searchInput.addEventListener('input', function () {
          cutePetStoreDraftQuery = searchInput.value;
        });
        searchInput.addEventListener('keydown', function (e) {
          if (e.key === 'Enter') {
            cutePetStoreDraftQuery = searchInput.value;
            apiAction({ action: 'refreshCutePetStore', query: cutePetStoreDraftQuery }, true);
          }
        });
      }
      var btnSearch = el('btn-pet-store-search');
      if (btnSearch) {
        btnSearch.addEventListener('click', function () {
          cutePetStoreDraftQuery = searchInput ? searchInput.value : '';
          apiAction({ action: 'refreshCutePetStore', query: cutePetStoreDraftQuery }, true);
        });
      }
      var btnRefresh = el('btn-pet-store-refresh');
      if (btnRefresh) {
        btnRefresh.addEventListener('click', function () {
          cutePetStoreDraftQuery = searchInput ? searchInput.value : '';
          apiAction({ action: 'refreshCutePetStore', query: cutePetStoreDraftQuery }, true);
        });
      }
      var btnRetry = el('btn-pet-store-retry');
      if (btnRetry) {
        btnRetry.addEventListener('click', function () {
          apiAction({ action: 'refreshCutePetStore', query: cutePetStoreDraftQuery }, true);
        });
      }
      var btnMore = el('btn-pet-store-more');
      if (btnMore) {
        btnMore.addEventListener('click', function () {
          apiAction({ action: 'loadMoreCutePetStore' }, true);
        });
      }
      container.querySelectorAll('[data-store-download]').forEach(function (btn) {
        btn.addEventListener('click', function () {
          var itemId = Number(btn.getAttribute('data-store-download'));
          apiAction({ action: 'downloadStoreCutePet', itemId: itemId });
        });
      });
      container.querySelectorAll('[data-select-installed]').forEach(function (btn) {
        btn.addEventListener('click', function () {
          apiAction({ action: 'selectCutePet', petId: btn.getAttribute('data-select-installed') });
        });
      });
      container.querySelectorAll('[data-store-cloud]').forEach(function (btn) {
        btn.addEventListener('click', function () {
          showToast('网盘资源请在官网下载后通过本地 ZIP 导入');
        });
      });
    }

    container.querySelectorAll('[data-pet-tab]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        cutePetTab = btn.getAttribute('data-pet-tab');
        render();
      });
    });
  }

  function uploadPetZip(file) {
    var statusEl = el('pet-upload-status');
    var progWrap = el('pet-progress-wrap');
    var progBar = el('pet-progress-bar');
    var btn = el('btn-pick-pet-zip');

    btn.disabled = true;
    progWrap.classList.remove('hidden');
    progBar.style.width = '5%';
    statusEl.textContent = '正在上传「' + file.name + '」...';

    var xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/pet/import', true);
    if (remoteToken) xhr.setRequestHeader('X-XiaoOu-Token', remoteToken);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));

    xhr.upload.onprogress = function (evt) {
      if (evt.lengthComputable) {
        var pct = Math.round((evt.loaded / evt.total) * 100);
        progBar.style.width = pct + '%';
        statusEl.textContent = pct < 100 ? ('正在上传：' + pct + '%') : '上传完成，车机正在校验并解析 PAG 动画...';
      }
    };

    xhr.onload = function () {
      btn.disabled = false;
      try {
        var res = JSON.parse(xhr.responseText);
        showToast(res.message || (res.ok ? '萌宠导入成功' : '导入失败'));
        if (res.ok) {
          fetchState();
        } else {
          progWrap.classList.add('hidden');
          statusEl.textContent = res.message || '导入失败，请检查 ZIP 格式';
        }
      } catch (_) {
        progWrap.classList.add('hidden');
        showToast('解析响应失败');
      }
    };

    xhr.onerror = function () {
      btn.disabled = false;
      progWrap.classList.add('hidden');
      statusEl.textContent = '上传中断，请确认手机与车机仍在同一网络';
      showToast('上传失败，请检查网络连接');
    };

    xhr.send(file);
  }

  // ==================== 4. 天气服务设置 (API 与 Key 填写) ====================
  function renderWeatherPage(container) {
    var w = state.weather || {};
    var hasKey = !!(w.hasApiKey || (w.apiKey && w.apiKey.trim().length > 0));
    var canQw = w.enableQWeather && hasKey;
    var keyPlaceholder = hasKey
      ? ('已配置 (' + (w.apiKeyMasked || '****') + ')，留空保持不变，如需修改请重新粘贴')
      : '请粘贴和风天气 API Key';
    var carTempBadge = w.carOutsideTempC !== null && w.carOutsideTempC !== undefined
      ? ('实车当前 ' + Number(w.carOutsideTempC).toFixed(1).replace(/\.0$/, '') + '°C')
      : '等待实车温度信号';

    var html = '<div class="stack">' +
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<div>' +
            '<div class="row-title-wrap">' +
              '<span class="card-title">即时更新实时天气</span>' +
              '<span class="mini-badge ' + (canQw ? 'green' : '') + '">' + (canQw ? '和风高精度' : 'Open-Meteo') + '</span>' +
            '</div>' +
            '<div class="card-desc">同步当前车辆位置实况气象与降水预警</div>' +
          '</div>' +
          '<button type="button" class="neu-btn neu-btn-primary neu-btn-sm" id="btn-weather-refresh">立即更新</button>' +
        '</div>' +
      '</div>' +
      renderSwitchCard('wx-car-temp', '优先使用实车车外温度', '直接读取 CAN 车外温度传感器（' + carTempBadge + '）', w.useCarOutsideTemp) +
      renderSwitchCard('wx-enable-qw', '开启和风高精度天气', '开启后使用下方专属 API Host 与 Key；关闭自动回落 Open-Meteo', w.enableQWeather) +
      '<div class="neu-card ' + (w.enableQWeather ? 'active-border' : '') + '">' +
        '<div class="card-header">' +
          '<span class="card-title">和风天气专属 API 与 Key</span>' +
          '<span class="pill ' + (w.isQWeatherConnected ? 'pill-green' : 'pill-gray') + '">' + (w.isQWeatherConnected ? '凭据就绪' : '未验证/未配置') + '</span>' +
        '</div>' +
        '<label class="form-label" for="input-qw-host">专属 API Host</label>' +
        '<div class="form-hint">控制台分配的请求域名（无需携带 https://，如 devapi.qweather.com）</div>' +
        '<input type="text" class="input-box" style="margin-top:6px;" id="input-qw-host" value="' + esc(w.apiHost || 'devapi.qweather.com') + '" placeholder="devapi.qweather.com" />' +
        '<label class="form-label" for="input-qw-key">API Key 密钥</label>' +
        '<div class="form-hint">在手机上可直接粘贴和风 Web API Key，确认后车机立即同步</div>' +
        '<input type="text" class="input-box" style="margin-top:6px;" id="input-qw-key" value="" placeholder="' + esc(keyPlaceholder) + '" />' +
        '<div class="neu-inset" style="padding:10px 12px;margin-top:12px;font-size:12px;color:var(--text-secondary);">' +
          '<span class="dot ' + (w.isQWeatherConnected ? 'dot-green' : 'dot-amber') + '" style="margin-right:6px;"></span>' +
          '<span id="qw-test-result">' + esc(w.lastTestResult || '未测试') + '</span>' +
        '</div>' +
        '<div class="btn-group">' +
          '<button type="button" class="neu-btn neu-btn-primary" id="btn-qw-save" style="flex:1;">确认并实时应用</button>' +
          '<button type="button" class="neu-btn" id="btn-qw-test">测试连接</button>' +
          '<button type="button" class="neu-btn neu-btn-danger" id="btn-qw-clear">清空</button>' +
        '</div>' +
      '</div>' +
    '</div>';

    container.innerHTML = html;

    el('btn-weather-refresh').addEventListener('click', function () {
      apiAction({ action: 'refreshWeather' });
    });
    bindSwitch('wx-car-temp', function (v) { apiAction({ action: 'toggleUseCarOutsideTemp', enabled: v }); });
    bindSwitch('wx-enable-qw', function (v) { apiAction({ action: 'toggleEnableQWeather', enabled: v }); });

    el('btn-qw-save').addEventListener('click', function () {
      apiAction({
        action: 'saveQWeatherConfig',
        host: el('input-qw-host').value,
        key: el('input-qw-key').value
      });
    });

    el('btn-qw-test').addEventListener('click', function () {
      var btn = el('btn-qw-test');
      btn.disabled = true;
      btn.textContent = '测试中...';
      apiAction({
        action: 'testQWeatherConnection',
        host: el('input-qw-host').value,
        key: el('input-qw-key').value
      }).finally(function () {
        btn.disabled = false;
        btn.textContent = '测试连接';
      });
    });

    el('btn-qw-clear').addEventListener('click', function () {
      openConfirm('清空和风凭据', '确定要清空已保存的和风天气 API Host 与 Key 吗？', function () {
        apiAction({ action: 'clearQWeatherCredentials' });
      });
    });
  }

  // ==================== 5. 歌词设置 (导入和管理歌词源 + 高级接口) ====================
  function renderLyricsPage(container) {
    var l = state.lyrics || {};
    var sources = l.sources || [];
    var enabledCount = sources.filter(function (s) { return s.enabled; }).length;

    var html = '<div class="stack">' +
      // 导入歌词源模块
      '<div class="neu-card active-border">' +
        '<div class="card-title">导入歌词源插件</div>' +
        '<div class="card-desc">支持手机上传 .js / .json / .zip 插件包，或直接粘贴在线 URL 解析导入，确认后车机实时生效。</div>' +
        '<div class="neu-inset tab-bar" style="margin-top:10px;">' +
          '<button type="button" class="tab-btn' + (lyricsImportTab === 'file' ? ' active' : '') + '" data-import-tab="file">从手机文件导入</button>' +
          '<button type="button" class="tab-btn' + (lyricsImportTab === 'url' ? ' active' : '') + '" data-import-tab="url">从 URL 链接导入</button>' +
        '</div>';

    if (lyricsImportTab === 'file') {
      html += '<div class="neu-inset upload-zone" style="margin-top:10px;">' +
        '<input type="file" id="lyric-file-input" accept=".js,.json,.zip,application/javascript,text/javascript,application/json,application/zip" class="hidden" />' +
        '<button type="button" class="neu-btn neu-btn-primary" id="btn-pick-lyric-file">选择 .js / .json / .zip 文件</button>' +
        '<div class="form-hint" id="lyric-file-hint">支持单个 JS 源、JSON 合集或 ZIP 歌词源压缩包</div>' +
      '</div>';
    } else {
      var effectiveImportUrl = parsedCollectionUrl || l.savedSourceUrl || '';
      html += '<div class="input-row" style="margin-top:10px;">' +
        '<input type="url" class="input-box" id="input-lyric-import-url" placeholder="粘贴 .zip / .json / .js 链接 (https://...)" value="' + esc(effectiveImportUrl) + '" />' +
        '<button type="button" class="neu-btn neu-btn-primary" id="btn-parse-lyric-url">解析</button>' +
        (effectiveImportUrl ? '<button type="button" class="neu-btn" id="btn-update-lyric-url">更新</button>' : '') +
      '</div>';
    }
    if (l.savedSourceUrl) {
      html += '<div class="neu-inset" style="margin-top:10px;padding:8px 10px;display:flex;align-items:center;justify-content:space-between;gap:8px;">' +
        '<div style="min-width:0;flex:1;">' +
          '<div style="font-size:11px;color:var(--text-muted);">已记录订阅链接</div>' +
          '<div style="font-size:12px;word-break:break-all;color:var(--text-primary);">' + esc(l.savedSourceUrl) + '</div>' +
        '</div>' +
        '<button type="button" class="neu-btn neu-btn-sm neu-btn-primary" id="btn-update-saved-source-url">更新</button>' +
      '</div>';
    }

    if (parsedImportSources.length > 0) {
      var checkedIds = parsedImportSources.filter(function (it, idx) {
        var key = it.id || ('idx_' + idx);
        return parsedImportChecked[key] !== false;
      });
      html += '<div style="margin-top:12px;">' +
        '<div class="card-header"><span class="card-title" style="font-size:13px;">已解析出 ' + parsedImportSources.length + ' 个歌词源</span>' +
        '<button type="button" class="neu-btn neu-btn-sm" id="btn-clear-parsed">清空列表</button></div>' +
        '<div class="source-list">';

      parsedImportSources.forEach(function (it, idx) {
        var key = it.id || ('idx_' + idx);
        var checked = parsedImportChecked[key] !== false;
        html += '<div class="neu-inset source-item" style="padding:10px;">' +
          '<div class="source-top">' +
            '<button type="button" class="neu-check' + (checked ? ' checked' : '') + '" data-toggle-parsed="' + esc(key) + '">' + (checked ? '✓' : '') + '</button>' +
            '<div class="source-meta">' +
              '<div class="card-title" style="font-size:13px;">' + esc(it.name || it.id) + '</div>' +
              '<div class="source-url">版本 v' + esc(it.version || '1.0.0') + (it.author ? (' · 作者 ' + esc(it.author)) : '') + '</div>' +
            '</div>' +
          '</div>' +
        '</div>';
      });

      html += '</div>' +
        '<div class="btn-group">' +
          '<button type="button" class="neu-btn neu-btn-primary" id="btn-confirm-import-sources" style="width:100%;">立即导入并启用 (' + checkedIds.length + ')</button>' +
        '</div>' +
      '</div>';
    }

    html += '</div>' +
      // 管理已安装歌词源
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<div class="row-title-wrap">' +
            '<span class="card-title">管理已安装歌词源</span>' +
            '<span class="mini-badge blue">已启用 ' + enabledCount + ' / ' + sources.length + '</span>' +
          '</div>' +
        '</div>' +
        '<div class="card-desc">勾选启用、调整轮询优先级顺序或删除非默认歌词源</div>' +
        '<div class="source-list">';

    sources.forEach(function (src, idx) {
      var isDefault = (src.id || '').toLowerCase().indexOf('gdstudio') >= 0 || (src.name || '').toLowerCase().indexOf('gd studio') >= 0;
      html += '<div class="neu-inset source-item' + (src.enabled ? ' enabled' : '') + '">' +
        '<div class="source-top">' +
          '<button type="button" class="neu-check' + (src.enabled ? ' checked' : '') + '" data-toggle-src="' + esc(src.id) + '">' + (src.enabled ? '✓' : '') + '</button>' +
          '<span class="mini-badge ' + (src.enabled ? 'green' : '') + '">#' + (idx + 1) + '</span>' +
          '<div class="source-meta">' +
            '<div class="row-title-wrap">' +
              '<span class="card-title" style="font-size:13px;">' + esc(src.name) + '</span>' +
              '<span class="mini-badge">' + esc(isDefault ? '默认内置源' : (src.category || '歌词源')) + '</span>' +
              (src.version ? '<span class="mini-badge blue">' + esc(String(src.version).charAt(0).toLowerCase() === 'v' ? src.version : ('v' + src.version)) + '</span>' : '') +
            '</div>' +
            '<div class="source-url">' + esc(src.url) + '</div>' +
          '</div>' +
        '</div>' +
        '<div class="source-controls">' +
          (idx > 0 ? '<button type="button" class="neu-btn neu-btn-sm" data-move-src="' + esc(src.id) + '" data-dir="-1">↑ 上移</button>' : '') +
          (idx < sources.length - 1 ? '<button type="button" class="neu-btn neu-btn-sm" data-move-src="' + esc(src.id) + '" data-dir="1">↓ 下移</button>' : '') +
          (isDefault
            ? '<span class="pill pill-gray">受保护</span>'
            : '<button type="button" class="neu-btn neu-btn-sm neu-btn-danger" data-del-src="' + esc(src.id) + '" data-src-name="' + esc(src.name) + '">删除</button>') +
        '</div>' +
      '</div>';
    });

    html += '</div></div>' +
      '<div class="neu-card">' +
        '<div class="card-title">外语歌词显示</div>' +
        '<div class="card-desc">双语歌曲固定仅展示所选轨道；无翻译歌曲自动保留原文</div>' +
        '<div class="choice-grid">' +
          '<button type="button" class="choice-btn' + (!l.preferTranslationLyrics ? ' active' : '') + '" data-lyric-lang="original">' +
            '<span class="choice-title">原文</span>' +
            '<span class="choice-sub">默认显示外语原词</span>' +
          '</button>' +
          '<button type="button" class="choice-btn' + (l.preferTranslationLyrics ? ' active' : '') + '" data-lyric-lang="translation">' +
            '<span class="choice-title">翻译</span>' +
            '<span class="choice-sub">优先显示中文译文</span>' +
          '</button>' +
        '</div>' +
      '</div>' +
      renderSwitchCard('lyr-default-clock', '未匹配到歌词显示默认时钟画面', '播放音乐未检索到歌词时自动切回默认时钟天气界面', l.showDefaultClockWhenNoLyrics) +
      renderSliderHtml('lyr-offset', '歌词时间偏移', '微调蓝牙或车机音源延迟导致的词曲不同步', l.timeOffset, -2000, 2000, 100, 0, ' ms') +
      '<div class="neu-card">' +
        '<div class="card-title">自定义接口与鉴权凭据</div>' +
        '<div class="card-desc">配置私有歌词解析网关、专辑封面服务及鉴权 Token</div>' +
        '<label class="form-label" for="input-custom-lyric-url">自定义歌词 地址URL</label>' +
        '<input type="url" class="input-box" style="margin-top:6px;" id="input-custom-lyric-url" value="' + esc(l.customLyricUrl || '') + '" placeholder="https://..." />' +
        '<label class="form-label" for="input-custom-cover-url">自定义封面 地址URL</label>' +
        '<input type="url" class="input-box" style="margin-top:6px;" id="input-custom-cover-url" value="' + esc(l.customCoverUrl || '') + '" placeholder="https://..." />' +
        '<label class="form-label" for="input-custom-api-key">API Key 鉴权凭据</label>' +
        '<input type="text" class="input-box" style="margin-top:6px;" id="input-custom-api-key" value="' + esc(l.customApiKey || '') + '" placeholder="无鉴权要求可留空" />' +
        '<div class="btn-group">' +
          '<button type="button" class="neu-btn neu-btn-primary" id="btn-save-custom-urls" style="width:100%;">保存并实时应用自定义接口</button>' +
        '</div>' +
      '</div>' +
    '</div>';

    container.innerHTML = html;

    container.querySelectorAll('[data-import-tab]').forEach(function (tab) {
      tab.addEventListener('click', function () {
        lyricsImportTab = tab.getAttribute('data-import-tab');
        renderDetail('LYRICS_SETTINGS');
      });
    });

    if (lyricsImportTab === 'file') {
      var lInput = el('lyric-file-input');
      el('btn-pick-lyric-file').addEventListener('click', function () {
        lInput.click();
      });
      lInput.addEventListener('change', function () {
        if (!lInput.files || !lInput.files.length) return;
        uploadLyricSourceFile(lInput.files[0]);
        lInput.value = '';
      });
    } else {
      el('btn-parse-lyric-url').addEventListener('click', function () {
        var url = el('input-lyric-import-url').value.trim();
        if (!url) {
          showToast('请输入歌词源 URL');
          return;
        }
        var btn = el('btn-parse-lyric-url');
        btn.disabled = true;
        btn.textContent = '解析中...';
        fetch('/api/action', {
          method: 'POST',
          headers: authHeaders({ 'Content-Type': 'application/json' }),
          body: JSON.stringify({ action: 'parseSourceUrl', url: url })
        })
          .then(function (r) { return r.json(); })
          .then(function (res) {
            if (res.ok && res.items) {
              parsedCollectionUrl = url;
              parsedImportSources = res.items;
              parsedImportChecked = {};
              res.items.forEach(function (it, idx) {
                parsedImportChecked[it.id || ('idx_' + idx)] = true;
              });
              showToast(res.message);
              renderDetail('LYRICS_SETTINGS');
            } else {
              showToast(res.message || '解析失败');
            }
          })
          .catch(function (err) { showToast('解析异常: ' + err.message); })
          .finally(function () {
            btn.disabled = false;
            btn.textContent = '解析';
          });
      });
      if (el('btn-update-lyric-url')) {
        el('btn-update-lyric-url').addEventListener('click', function () {
          var url = el('input-lyric-import-url').value.trim();
          if (!url) {
            showToast('请输入歌词源 URL');
            return;
          }
          var uBtn = el('btn-update-lyric-url');
          uBtn.disabled = true;
          uBtn.textContent = '更新中...';
          apiAction({ action: 'updateSourcesFromUrl', url: url }).finally(function () {
            uBtn.disabled = false;
            uBtn.textContent = '更新';
          });
        });
      }
    }

    if (el('btn-update-saved-source-url')) {
      el('btn-update-saved-source-url').addEventListener('click', function () {
        var sBtn = el('btn-update-saved-source-url');
        sBtn.disabled = true;
        sBtn.textContent = '更新中...';
        apiAction({ action: 'updateSourcesFromUrl' }).finally(function () {
          sBtn.disabled = false;
          sBtn.textContent = '更新';
        });
      });
    }

    if (el('btn-clear-parsed')) {
      el('btn-clear-parsed').addEventListener('click', function () {
        parsedImportSources = [];
        parsedImportChecked = {};
        renderDetail('LYRICS_SETTINGS');
      });
    }

    container.querySelectorAll('[data-toggle-parsed]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var key = btn.getAttribute('data-toggle-parsed');
        parsedImportChecked[key] = parsedImportChecked[key] === false;
        renderDetail('LYRICS_SETTINGS');
      });
    });

    if (el('btn-confirm-import-sources')) {
      el('btn-confirm-import-sources').addEventListener('click', function () {
        var selected = parsedImportSources.filter(function (it, idx) {
          return parsedImportChecked[it.id || ('idx_' + idx)] !== false;
        });
        if (!selected.length) {
          showToast('请至少勾选一个歌词源');
          return;
        }
        apiAction({
          action: 'importSourceItems',
          items: selected,
          collectionUrl: parsedCollectionUrl
        }).then(function (res) {
          if (res && res.ok) {
            parsedImportSources = [];
            parsedImportChecked = {};
            renderDetail('LYRICS_SETTINGS');
          }
        });
      });
    }

    container.querySelectorAll('[data-toggle-src]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({ action: 'toggleSourceEnabled', sourceId: btn.getAttribute('data-toggle-src') });
      });
    });

    container.querySelectorAll('[data-move-src]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({
          action: 'moveSource',
          sourceId: btn.getAttribute('data-move-src'),
          direction: Number(btn.getAttribute('data-dir'))
        });
      });
    });

    container.querySelectorAll('[data-del-src]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var id = btn.getAttribute('data-del-src');
        var name = btn.getAttribute('data-src-name');
        openConfirm('删除歌词源', '确定要删除歌词源「' + name + '」吗？', function () {
          apiAction({ action: 'deleteSource', sourceId: id });
        });
      });
    });

    container.querySelectorAll('[data-lyric-lang]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var preferTranslation = btn.getAttribute('data-lyric-lang') === 'translation';
        apiAction({ action: 'setPreferTranslationLyrics', preferTranslation: preferTranslation });
      });
    });

    bindSwitch('lyr-default-clock', function (v) {
      apiAction({ action: 'toggleShowDefaultClockWhenNoLyrics', enabled: v });
    });
    bindSlider('lyr-offset', function (v) {
      apiAction({ action: 'setLyricsTimeOffset', offsetMs: v }, true);
    });

    el('btn-save-custom-urls').addEventListener('click', function () {
      apiAction({
        action: 'saveCustomLyricsUrls',
        customLyricUrl: el('input-custom-lyric-url').value,
        customCoverUrl: el('input-custom-cover-url').value,
        customApiKey: el('input-custom-api-key').value
      });
    });
  }

  function uploadLyricSourceFile(file) {
    var hint = el('lyric-file-hint');
    var btn = el('btn-pick-lyric-file');
    btn.disabled = true;
    hint.textContent = '正在上传并解析「' + file.name + '」...';

    var xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/lyrics/source/parse-file', true);
    if (remoteToken) xhr.setRequestHeader('X-XiaoOu-Token', remoteToken);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));

    xhr.onload = function () {
      btn.disabled = false;
      try {
        var res = JSON.parse(xhr.responseText);
        if (res.ok && res.items) {
          parsedCollectionUrl = '';
          parsedImportSources = res.items;
          parsedImportChecked = {};
          res.items.forEach(function (it, idx) {
            parsedImportChecked[it.id || ('idx_' + idx)] = true;
          });
          showToast(res.message);
          renderDetail('LYRICS_SETTINGS');
        } else {
          hint.textContent = res.message || '解析失败';
          showToast(res.message || '解析失败');
        }
      } catch (_) {
        hint.textContent = '解析返回格式异常';
        showToast('解析失败');
      }
    };

    xhr.onerror = function () {
      btn.disabled = false;
      hint.textContent = '上传失败，请检查与车机的局域网连接';
      showToast('上传失败');
    };

    xhr.send(file);
  }

  // ==================== 6. 全屏歌词设置 ====================
  function renderFullscreenLyricsPage(container) {
    var l = state.lyrics || {};
    var skins = l.skins || [];
    var lockedCls = l.masterEnabled ? '' : ' locked-area';

    var html = '<div class="stack">' +
      renderSwitchCard('fl-master', '启用全屏歌词', '开启后在副屏界面全屏展示流动逐字歌词与高保真专辑视觉', l.masterEnabled) +
      (!l.masterEnabled
        ? '<div class="neu-inset" style="padding:11px 14px;font-size:12px;color:var(--text-secondary);">ⓘ 全屏歌词已关闭，开启上方开关后可调整外观皮肤与排版参数</div>'
        : '') +
      '<div class="stack' + lockedCls + '">' +
        '<div class="neu-card">' +
          '<div class="card-header">' +
            '<span class="card-title">皮肤主题</span>' +
            '<button type="button" class="neu-btn neu-btn-sm" id="btn-fl-reset">重置默认</button>' +
          '</div>' +
          '<div class="card-desc">动感波浪采用居中对齐，其余皮肤采用左对齐排版</div>' +
          '<div class="choice-grid">' +
            skins.map(function (sk) {
              var active = sk.id === l.skinTheme;
              return '<button type="button" class="choice-btn' + (active ? ' active' : '') + '" data-skin="' + esc(sk.id) + '">' +
                '<span class="choice-title">' + esc(sk.label) + '</span>' +
                '<span class="choice-sub">' + (active ? '当前使用' : '切换皮肤') + '</span>' +
              '</button>';
            }).join('') +
          '</div>' +
        '</div>' +
        renderSliderHtml('fl-split', '左右风格比', '调节专辑封面区与歌词区宽度比例（默认 25%）', l.splitRatio, 15, 80, 5, 25, '%') +
        renderSliderHtml('fl-cover', '封面缩放', '缩放左侧专辑封面尺寸（默认 85%）', l.coverScale, 50, 150, 5, 85, '%') +
        renderSliderHtml('fl-title', '歌名字号', '调节歌曲标题文字大小（默认 27px）', l.titleFontSize, 14, 36, 1, 27, 'px') +
        renderSliderHtml('fl-lyric', '歌词字号', '调节主高亮歌词文字大小（默认 88px）', l.lyricFontSize, 50, 130, 2, 88, 'px') +
      '</div>' +
    '</div>';

    container.innerHTML = html;

    bindSwitch('fl-master', function (v) { apiAction({ action: 'toggleMasterLyrics', enabled: v }); });
    if (l.masterEnabled) {
      el('btn-fl-reset').addEventListener('click', function () {
        apiAction({ action: 'resetLyricsSliders' });
      });
      container.querySelectorAll('[data-skin]').forEach(function (btn) {
        btn.addEventListener('click', function () {
          apiAction({ action: 'setSkinTheme', skinTheme: btn.getAttribute('data-skin') });
        });
      });
      bindSlider('fl-split', function (v) { apiAction({ action: 'setSplitRatio', value: v }, true); });
      bindSlider('fl-cover', function (v) { apiAction({ action: 'setCoverScale', value: v }, true); });
      bindSlider('fl-title', function (v) { apiAction({ action: 'setTitleFontSize', value: v }, true); });
      bindSlider('fl-lyric', function (v) { apiAction({ action: 'setLyricFontSize', value: v }, true); });
    }
  }

  // ==================== 7. 智能场景联动 ====================
  function renderSmartScenePage(container) {
    var sc = state.smartScene || {};
    var html = '<div class="stack">' +
      renderSwitchCard('sc-turn', '转向灯联动', '开启转向灯或双闪时，副屏边框同频呼吸闪烁', sc.turnSignalSyncEnabled) +
      renderSwitchCard('sc-lane', '变道辅助联动', '侧后方盲区来车预警与打灯变道强闪警示', sc.laneChangeAssistEnabled) +
      renderSwitchCard('sc-ambient', '座舱氛围灯音乐同步', '播放音乐时全车氛围灯随低音节拍实时律动', sc.ambientSyncMasterEnabled);

    if (sc.ambientSyncMasterEnabled) {
      html += '<div class="neu-card active-border">' +
        '<div class="card-title">氛围灯色彩模式</div>' +
        '<div class="card-desc">选择音乐律动时的色彩变化方式</div>' +
        '<div class="choice-grid">' +
          '<button type="button" class="choice-btn' + (sc.colorFollowsCover ? ' active' : '') + '" data-color-mode="cover">' +
            '<span class="choice-title">根据封面颜色变换</span>' +
            '<span class="choice-sub">整曲锁定专辑主色调</span>' +
          '</button>' +
          '<button type="button" class="choice-btn' + (!sc.colorFollowsCover ? ' active' : '') + '" data-color-mode="system">' +
            '<span class="choice-title">使用系统设置颜色</span>' +
            '<span class="choice-sub">保留原车中控色仅律动</span>' +
          '</button>' +
        '</div>' +
      '</div>' +
      renderSliderHtml('sc-bright', '基准亮度', '调节白天律动基础亮度，夜间自动按 50% 柔和输出', sc.customBrightnessPercent, 10, 100, 10, 80, '%') +
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<span class="card-title">氛围灯运行状态</span>' +
          '<span class="pill ' + (sc.isServiceConnected ? 'pill-green' : 'pill-gray') + '">' + (sc.isServiceConnected ? '服务已连接' : '连接中') + '</span>' +
        '</div>' +
        '<div class="card-desc">' +
          (sc.isNightMode ? '🌙 当前时段：夜间模式（自动柔和减半）' : '☀️ 当前时段：白天模式') +
          ' · 实发比例：' + Math.round((sc.effectiveScale || 0.8) * 100) + '%' +
        '</div>' +
      '</div>';
    }

    html += '</div>';
    container.innerHTML = html;

    bindSwitch('sc-turn', function (v) { apiAction({ action: 'toggleTurnSignalSync', enabled: v }); });
    bindSwitch('sc-lane', function (v) { apiAction({ action: 'toggleLaneChangeAssist', enabled: v }); });
    bindSwitch('sc-ambient', function (v) { apiAction({ action: 'toggleAmbientSync', enabled: v }); });

    container.querySelectorAll('[data-color-mode]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({
          action: 'selectAmbientColorMode',
          isCoverMode: btn.getAttribute('data-color-mode') === 'cover'
        });
      });
    });
    bindSlider('sc-bright', function (v) {
      apiAction({ action: 'setAmbientCustomBrightness', percent: v }, true);
    });
  }

  // ==================== 8. 快捷控制 (原车快捷键) ====================
  function renderQuickControlPage(container) {
    var qc = state.quickControl || {};
    var oilOn = !!qc.oilKeyTrunkEnabled;
    var triggerMode = qc.oilKeyTriggerMode === 'long' ? 'long' : 'short';
    var html = '<div class="stack">' +
      '<div class="section-header">' +
        '<div class="section-accent"></div>' +
        '<span class="section-title">原车快捷键</span>' +
        '<span class="section-hint">方向盘与实体按键功能扩展</span>' +
      '</div>' +
      renderSwitchCard(
        'qc-sw-media',
        '兼容三方播放器上一曲/下一曲',
        '按下方向盘上一曲/下一曲（接听/挂断）按键时，自动兼容控制第三方播放器切歌；来电通话及原车音源自动避让',
        !!qc.steeringWheelMediaControlEnabled
      ) +
      '<div class="neu-card' + (oilOn ? ' active-border' : '') + '">' +
        '<div class="card-header">' +
          '<div>' +
            '<div class="row-title-wrap">' +
              '<span class="card-title">加油键改开关后备箱</span>' +
              '<span class="mini-badge ' + (oilOn ? 'green' : '') + '">' + (oilOn ? (triggerMode === 'long' ? '已开启 · 长按' : '已开启 · 短按') : '已关闭') + '</span>' +
            '</div>' +
            '<div class="card-desc">在 P 挡按下原车「加油」实体按键时，同步触发电动后备箱开/关（支持短按或长按）</div>' +
          '</div>' +
          renderSwitchHtml('qc-oil-trunk', oilOn) +
        '</div>' +
        '<div class="neu-inset" style="padding:10px 12px;margin-top:10px;background:#FFFBEB;">' +
          '<div style="font-size:12px;font-weight:700;color:#B45309;margin-bottom:3px;">权限提示：由于权限的原因，不能屏蔽原车功能</div>' +
          '<div style="font-size:11px;color:var(--text-secondary);line-height:1.45;">触发开关后备箱的同时，原车加油键本身功能仍会响应（短按仍会弹出加油提示并请求开启油箱盖，长按仍会跳转加油站导航）。</div>' +
        '</div>' +
        '<div style="margin-top:12px;">' +
          '<div class="card-title" style="font-size:13px;margin-bottom:8px;">触发方式选择</div>' +
          '<div class="choice-grid">' +
            '<button type="button" class="choice-btn' + (triggerMode === 'short' ? ' active' : '') + '" data-oil-mode="short">' +
              '<span class="choice-title">短按触发</span>' +
              '<span class="choice-sub">短按加油键开关后备箱</span>' +
            '</button>' +
            '<button type="button" class="choice-btn' + (triggerMode === 'long' ? ' active' : '') + '" data-oil-mode="long">' +
              '<span class="choice-title">长按触发</span>' +
              '<span class="choice-sub">长按加油键开关后备箱</span>' +
            '</button>' +
          '</div>' +
        '</div>' +
      '</div>' +
    '</div>';
    container.innerHTML = html;

    bindSwitch('qc-sw-media', function (v) {
      apiAction({ action: 'toggleSteeringWheelMediaControl', enabled: v });
    });
    bindSwitch('qc-oil-trunk', function (v) {
      apiAction({ action: 'toggleOilKeyTrunkControl', enabled: v });
    });
    container.querySelectorAll('[data-oil-mode]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        apiAction({
          action: 'setOilKeyTriggerMode',
          mode: btn.getAttribute('data-oil-mode')
        });
      });
    });
  }

  // ==================== 9. 服务设置 (调试日志开关 + 下载到手机 + 清空 + 缓存) ====================
  function renderServicePage(container) {
    var sv = state.service || {};
    var sizeKB = ((sv.logFileSizeBytes || 0) / 1024).toFixed(1);
    var cacheMB = Number(sv.cacheTotalMB || 0).toFixed(1);

    var html = '<div class="stack">' +
      // 调试日志模块（按需求重点突出：打开/关闭开关，打开后直接下载日志到手机，也可以清空日志内容）
      '<div class="neu-card' + (sv.debugLogEnabled ? ' active-border' : '') + '">' +
        '<div class="card-header">' +
          '<div>' +
            '<div class="row-title-wrap">' +
              '<span class="card-title">调试日志记录开关</span>' +
              '<span class="mini-badge ' + (sv.debugLogEnabled ? 'green' : '') + '">' + (sv.debugLogEnabled ? '记录中' : '已关闭') + '</span>' +
            '</div>' +
            '<div class="card-desc">捕获歌词源调度、气象报文与实车信号，当前日志体积：' + sizeKB + ' KB</div>' +
          '</div>' +
          renderSwitchHtml('srv-debug-log', sv.debugLogEnabled) +
        '</div>';

    if (sv.debugLogEnabled) {
      html += '<div class="btn-group">' +
        '<a class="neu-btn neu-btn-primary" href="' + apiUrl('/api/logs/download') + '" download style="flex:1;">下载日志到手机</a>' +
        '<button type="button" class="neu-btn" id="btn-toggle-log-preview">' + (logPreviewVisible ? '收起预览' : '查看日志') + '</button>' +
        '<button type="button" class="neu-btn neu-btn-danger" id="btn-clear-log">清空日志内容</button>' +
      '</div>';
      if (logPreviewVisible) {
        html += '<div class="neu-inset log-viewer" id="log-viewer-box">' +
          esc(logPreviewData || '正在加载日志内容...') +
        '</div>';
      }
    } else {
      html += '<div class="neu-inset" style="padding:10px 12px;margin-top:10px;font-size:12px;color:var(--text-secondary);">' +
        '打开调试日志开关后，可直接下载完整日志文件到手机或一键清空日志内容。' +
      '</div>';
    }

    html += '</div>' +
      renderSwitchCard('srv-boot', '开机启动', '车辆通电点火时自动在后台拉起核心投屏服务与悬浮窗', sv.bootAutoStart) +
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<div>' +
            '<div class="row-title-wrap">' +
              '<span class="card-title">清理缓存</span>' +
              '<span class="mini-badge blue">已占用 ' + cacheMB + ' MB</span>' +
            '</div>' +
            '<div class="card-desc">清理离线歌词与专辑封面缓存（保留个人设置与天气密钥）</div>' +
          '</div>' +
          '<button type="button" class="neu-btn neu-btn-primary neu-btn-sm" id="btn-clean-cache">清理缓存</button>' +
        '</div>' +
      '</div>' +
      renderSliderHtml('srv-cache-limit', '缓存空间上限', '超出配额后自动淘汰最旧的封面与歌词（默认 64 MB）', sv.cacheLimitMB, 8, 128, 8, 64, ' MB') +
      '<div class="neu-card">' +
        '<div class="card-header">' +
          '<span class="card-title">关于与版本信息</span>' +
          '<span class="pill pill-green">车机正式版</span>' +
        '</div>' +
        '<div class="card-desc">当前构建版本：' + esc(sv.appVersion || '--') + '<br/>针对 Android Automotive OS / 长安欧尚座舱深度优化适配</div>' +
      '</div>' +
    '</div>';

    container.innerHTML = html;

    bindSwitch('srv-debug-log', function (v) { apiAction({ action: 'toggleDebugLog', enabled: v }); });
    bindSwitch('srv-boot', function (v) { apiAction({ action: 'toggleBootAutoStart', enabled: v }); });

    if (el('btn-toggle-log-preview')) {
      el('btn-toggle-log-preview').addEventListener('click', function () {
        logPreviewVisible = !logPreviewVisible;
        if (logPreviewVisible) {
          logPreviewData = null;
          renderDetail('SERVICE_SETTINGS');
          fetch('/api/logs/preview', { cache: 'no-store', headers: authHeaders() })
            .then(function (r) { return r.json(); })
            .then(function (d) {
              logPreviewData = d.appLog || '(暂无日志)';
              if (d.crashLog && !d.crashLog.startsWith('(')) {
                logPreviewData += '\n\n=== 崩溃日志 ===\n' + d.crashLog;
              }
              var box = el('log-viewer-box');
              if (box) box.textContent = logPreviewData;
            })
            .catch(function () {
              logPreviewData = '读取日志失败';
              var box = el('log-viewer-box');
              if (box) box.textContent = logPreviewData;
            });
        } else {
          renderDetail('SERVICE_SETTINGS');
        }
      });
    }

    if (el('btn-clear-log')) {
      el('btn-clear-log').addEventListener('click', function () {
        openConfirm('清空调试日志', '确定要清空车机本地记录的全部调试日志内容吗？', function () {
          logPreviewData = '(日志已清空)';
          apiAction({ action: 'clearDebugLog' });
        });
      });
    }

    el('btn-clean-cache').addEventListener('click', function () {
      apiAction({ action: 'cleanCache' });
    });
    bindSlider('srv-cache-limit', function (v) {
      apiAction({ action: 'setCacheLimitMB', limitMB: v }, true);
    });
  }

  function renderSwitchCard(id, title, desc, checked) {
    return '<div class="neu-card' + (checked ? ' active-border' : '') + '">' +
      '<div class="card-header">' +
        '<div style="flex:1;min-width:0;">' +
          '<div class="card-title">' + esc(title) + '</div>' +
          '<div class="card-desc">' + esc(desc) + '</div>' +
        '</div>' +
        renderSwitchHtml(id, checked) +
      '</div>' +
    '</div>';
  }

  function bindSwitch(id, onToggle) {
    var sw = el(id);
    if (!sw) return;
    sw.addEventListener('click', function () {
      var cur = sw.getAttribute('aria-checked') === 'true';
      var next = !cur;
      sw.setAttribute('aria-checked', String(next));
      onToggle(next);
    });
  }

  // ==================== 全局事件绑定与初始化 ====================
  el('btn-refresh-all').addEventListener('click', function () {
    fetchState().then(function () { showToast('已同步车机最新设置'); });
  });

  el('btn-back-home').addEventListener('click', function () {
    activeCategory = null;
    render();
    window.scrollTo({ top: 0, behavior: 'smooth' });
  });

  el('switch-home-proj').addEventListener('click', function () {
    var cur = el('switch-home-proj').getAttribute('aria-checked') === 'true';
    apiAction({ action: 'toggleProjection', enabled: !cur });
  });

  el('confirm-cancel').addEventListener('click', closeConfirm);
  el('confirm-modal').addEventListener('click', function (e) {
    if (e.target === el('confirm-modal')) closeConfirm();
  });
  el('confirm-ok').addEventListener('click', function () {
    var cb = confirmCallback;
    closeConfirm();
    if (cb) cb();
  });

  fetchState().catch(function () {
    showToast('连接车机失败，请确认处于同一局域网');
  });
  connectSse();
})();
