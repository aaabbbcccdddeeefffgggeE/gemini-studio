package com.example.ui.webview

internal const val AI_AGENT_MODULES_JS = """
(function () {
  'use strict';
  if (window !== window.top) return;
  if (window.__AI_DOCK_MODULES_LOADED__) return;
  window.__AI_DOCK_MODULES_LOADED__ = true;
  window.__studioAgentModulesEnabled = true;

  var processed = new Set();
  var activeSigs = new Map();
  var armed = false;
  var armTimer = null;
  var checkTimer = null;
  var lastRouteKey = location.origin + location.pathname + location.search;
  var dockInputFocused = false;
  var wikiCache = new Map();
  var wikiInflight = new Map();
  var wikiCallbacks = new Map();
  var wikiSeq = 0;

  function rearmDelayed(delayMs) {
    armed = false;
    clearTimeout(armTimer);
    armTimer = setTimeout(function () { armed = true; }, delayMs);
  }
  rearmDelayed(2500);

  window.__onWikiImage = function (reqId, dataUrl) {
    var cb = wikiCallbacks.get(reqId);
    if (cb) {
      wikiCallbacks.delete(reqId);
      cb(dataUrl || '');
    }
  };

  function resolveSlideImage(slide, onReady) {
    if (!slide || !slide.image_query) {
      if (onReady) onReady('');
      return Promise.resolve('');
    }
    if (slide.image_base64) {
      if (onReady) onReady(slide.image_base64);
      return Promise.resolve(slide.image_base64);
    }
    var q = String(slide.image_query).trim();
    if (!q) {
      if (onReady) onReady('');
      return Promise.resolve('');
    }
    if (wikiCache.has(q)) {
      var cached = wikiCache.get(q);
      slide.image_base64 = cached;
      if (onReady) onReady(cached);
      return Promise.resolve(cached);
    }
    if (wikiInflight.has(q)) {
      return wikiInflight.get(q).then(function (dataUrl) {
        if (dataUrl) slide.image_base64 = dataUrl;
        if (onReady) onReady(dataUrl || '');
        return dataUrl || '';
      });
    }
    if (!window.AndroidAgent || typeof window.AndroidAgent.fetchWikiImage !== 'function') {
      if (onReady) onReady('');
      return Promise.resolve('');
    }
    var reqId = 'wk_' + (++wikiSeq);
    var p = new Promise(function (resolve) {
      var done = false;
      var timer = setTimeout(function () {
        if (!done) {
          done = true;
          wikiCallbacks.delete(reqId);
          wikiInflight.delete(q);
          resolve('');
        }
      }, 12000);
      wikiCallbacks.set(reqId, function (dataUrl) {
        if (done) return;
        done = true;
        clearTimeout(timer);
        wikiInflight.delete(q);
        var clean = dataUrl || '';
        wikiCache.set(q, clean);
        if (clean) slide.image_base64 = clean;
        resolve(clean);
      });
      try {
        window.AndroidAgent.fetchWikiImage(q, reqId);
      } catch (e) {
        if (!done) {
          done = true;
          clearTimeout(timer);
          wikiCallbacks.delete(reqId);
          wikiInflight.delete(q);
          resolve('');
        }
      }
    });
    wikiInflight.set(q, p);
    return p.then(function (dataUrl) {
      if (onReady) onReady(dataUrl || '');
      return dataUrl || '';
    });
  }

  function isAllowedAgentRoute() {
    var host = (location.hostname || '').toLowerCase();
    var path = (location.pathname || '/').toLowerCase();
    if (host === 'aistudio.google.com' || host.endsWith('.aistudio.google.com') || host === 'makersuite.google.com') {
      var blockedStudio = ['/apps', '/app/', '/library', '/apikey', '/usage', '/billing', '/settings', '/starter-apps', '/gallery', '/tune', '/datasets'];
      for (var i = 0; i < blockedStudio.length; i++) {
        if (path === blockedStudio[i] || path.indexOf(blockedStudio[i] + '/') === 0 || path.indexOf(blockedStudio[i]) === 0) {
          return false;
        }
      }
      return true;
    }
    return true;
  }

  function clearDockAndOverlay() {
    var dock = document.getElementById('ai-agent-dock');
    var overlay = document.getElementById('ai-agent-overlay');
    if (dock) dock.remove();
    if (overlay) overlay.remove();
    activeSigs.clear();
  }

  window.__setStudioAgentModulesEnabled = function (enabled) {
    window.__studioAgentModulesEnabled = !!enabled;
    if (!enabled) {
      clearDockAndOverlay();
    } else {
      scanAllModules();
    }
  };

  function makeEl(tag, css, text) {
    var el = document.createElement(tag);
    if (css) el.style.cssText = css;
    if (text !== undefined && text !== null) el.textContent = String(text);
    return el;
  }

  function makeBtn(label, css, onClick) {
    var b = makeEl(
      'button',
      'padding:9px 14px;border-radius:10px;border:none;cursor:pointer;font-size:13px;font-weight:600;background:#1E293B;color:#F8FAFC;min-height:40px;' + (css || ''),
      label
    );
    b.type = 'button';
    b.onclick = onClick;
    return b;
  }

  function syncDockInteractivity() {
    var dock = document.getElementById('ai-agent-dock');
    if (!dock) return;
    dock.style.opacity = dockInputFocused ? '0.25' : '1';
    var btns = dock.querySelectorAll('button');
    for (var i = 0; i < btns.length; i++) {
      btns[i].style.pointerEvents = dockInputFocused ? 'none' : 'auto';
    }
  }

  function isEditableElement(el) {
    if (!el || el.nodeType !== 1) return false;
    var tag = (el.tagName || '').toUpperCase();
    if (tag === 'TEXTAREA' || tag === 'INPUT') return true;
    return el.isContentEditable === true || (el.closest && !!el.closest('[contenteditable="true"]'));
  }

  document.addEventListener('focusin', function (ev) {
    if (isEditableElement(ev.target)) {
      dockInputFocused = true;
      syncDockInteractivity();
    }
  }, true);

  document.addEventListener('focusout', function () {
    setTimeout(function () {
      dockInputFocused = isEditableElement(document.activeElement);
      syncDockInteractivity();
    }, 120);
  }, true);

  function clampDockPosition(dock, left, top) {
    var w = dock.offsetWidth || 130;
    var h = dock.offsetHeight || 40;
    var maxL = Math.max(8, window.innerWidth - w - 8);
    var maxT = Math.max(8, window.innerHeight - h - 8);
    return {
      left: Math.min(Math.max(8, left), maxL),
      top: Math.min(Math.max(8, top), maxT)
    };
  }

  function ensureDock() {
    if (!document.body || !window.__studioAgentModulesEnabled || !isAllowedAgentRoute()) return null;
    var dock = document.getElementById('ai-agent-dock');
    if (!dock) {
      var savedPos = null;
      try {
        var rawPos = sessionStorage.getItem('__studioDockPos');
        if (rawPos) savedPos = JSON.parse(rawPos);
      } catch (e) {}

      var posCss = (savedPos && typeof savedPos.left === 'number' && typeof savedPos.top === 'number')
        ? ('top:' + savedPos.top + 'px;left:' + savedPos.left + 'px;right:auto;')
        : 'top:58px;right:10px;';

      dock = makeEl(
        'div',
        'position:fixed;' + posCss + 'z-index:999997;display:flex;flex-direction:column;gap:6px;align-items:flex-end;max-width:calc(100vw - 20px);pointer-events:none;transition:opacity 0.18s ease;touch-action:none;'
      );
      dock.id = 'ai-agent-dock';

      var dragState = { active: false, moved: false, startX: 0, startY: 0, origLeft: 0, origTop: 0 };
      dock.addEventListener('touchstart', function (ev) {
        if (!ev.touches || ev.touches.length !== 1) return;
        var rect = dock.getBoundingClientRect();
        dragState.active = true;
        dragState.moved = false;
        dragState.startX = ev.touches[0].clientX;
        dragState.startY = ev.touches[0].clientY;
        dragState.origLeft = rect.left;
        dragState.origTop = rect.top;
      }, { passive: true });

      dock.addEventListener('touchmove', function (ev) {
        if (!dragState.active || !ev.touches || ev.touches.length !== 1) return;
        var dx = ev.touches[0].clientX - dragState.startX;
        var dy = ev.touches[0].clientY - dragState.startY;
        if (!dragState.moved && (Math.abs(dx) > 8 || Math.abs(dy) > 8)) {
          dragState.moved = true;
          dock.dataset.dragging = '1';
        }
        if (dragState.moved) {
          ev.preventDefault();
          var clamped = clampDockPosition(dock, dragState.origLeft + dx, dragState.origTop + dy);
          dock.style.right = 'auto';
          dock.style.left = clamped.left + 'px';
          dock.style.top = clamped.top + 'px';
        }
      }, { passive: false });

      function endDrag() {
        if (!dragState.active) return;
        dragState.active = false;
        if (dragState.moved) {
          try {
            sessionStorage.setItem('__studioDockPos', JSON.stringify({
              left: parseFloat(dock.style.left) || 10,
              top: parseFloat(dock.style.top) || 58
            }));
          } catch (e) {}
          setTimeout(function () { dock.dataset.dragging = '0'; }, 80);
        }
      }
      dock.addEventListener('touchend', endDrag, { passive: true });
      dock.addEventListener('touchcancel', endDrag, { passive: true });

      document.body.appendChild(dock);
      syncDockInteractivity();
    }
    return dock;
  }

  function registerDockPill(key, label, bgColor, textColor, onOpen) {
    var dock = ensureDock();
    if (!dock) return;
    var id = 'ai-dock-pill-' + key;
    var btn = document.getElementById(id);
    if (!btn) {
      btn = makeEl(
        'button',
        'pointer-events:' + (dockInputFocused ? 'none' : 'auto') + ';padding:6px 11px;border-radius:999px;border:1px solid rgba(255,255,255,0.18);cursor:pointer;font-weight:700;font-size:12px;line-height:1.2;box-shadow:0 6px 20px rgba(0,0,0,0.38);font-family:system-ui,sans-serif;white-space:nowrap;' +
          'background:' + bgColor + ';color:' + textColor + ';'
      );
      btn.id = id;
      btn.type = 'button';
      dock.appendChild(btn);
    }
    btn.textContent = label;
    btn.onclick = function () {
      if (dock.dataset.dragging === '1') return;
      onOpen();
    };
  }

  function createOverlayShell(titleText, accentColor) {
    var old = document.getElementById('ai-agent-overlay');
    if (old) old.remove();

    var overlay = makeEl(
      'div',
      'position:fixed;inset:0;z-index:999999;background:rgba(2,6,23,0.93);display:flex;flex-direction:column;align-items:center;justify-content:center;font-family:system-ui,-apple-system,sans-serif;padding:14px;box-sizing:border-box;color:#F8FAFC;'
    );
    overlay.id = 'ai-agent-overlay';

    var header = makeEl(
      'div',
      'width:min(980px,100%);display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:10px;'
    );
    var titleEl = makeEl('div', 'font-size:16px;font-weight:700;color:' + (accentColor || '#38BDF8') + ';overflow:hidden;text-overflow:ellipsis;white-space:nowrap;', titleText);
    var closeTop = makeBtn('✕ Закрыть', 'background:#EF4444;color:#fff;', function () {
      overlay.remove();
    });
    header.append(titleEl, closeTop);

    var body = makeEl(
      'div',
      'width:min(980px,100%);max-height:74vh;background:#0F172A;border:1px solid rgba(255,255,255,0.12);border-radius:16px;padding:16px;box-sizing:border-box;overflow:auto;box-shadow:0 20px 60px rgba(0,0,0,0.6);'
    );

    var footer = makeEl(
      'div',
      'width:min(980px,100%);display:flex;gap:8px;margin-top:12px;flex-wrap:wrap;justify-content:center;'
    );

    overlay.append(header, body, footer);
    document.body.appendChild(overlay);
    return { overlay: overlay, body: body, footer: footer };
  }

  // =========================================================================
  // 1. SLIDES (.PPTX)
  // =========================================================================
  async function exportPptx(data) {
    var pending = (data.slides || []).map(function (s) {
      return resolveSlideImage(s);
    });
    await Promise.race([
      Promise.all(pending),
      new Promise(function (resolve) { setTimeout(resolve, 4500); })
    ]);

    if (window.AndroidAgent && typeof window.AndroidAgent.exportSlidesJson === 'function') {
      window.AndroidAgent.exportSlidesJson(JSON.stringify(data));
      return;
    }
    var Pptx = window.PptxGenJS || (typeof PptxGenJS !== 'undefined' ? PptxGenJS : null);
    if (!Pptx) {
      alert('Модуль экспорта PPTX недоступен');
      return;
    }
    var pres = new Pptx();
    pres.layout = 'LAYOUT_16x9';
    var bg = ((data.theme && data.theme.bg) || '#0F172A').replace('#', '');
    var fg = ((data.theme && data.theme.text) || '#F8FAFC').replace('#', '');
    var accent = ((data.theme && data.theme.accent) || '#38BDF8').replace('#', '');

    data.slides.forEach(function (s, idx) {
      var slide = pres.addSlide();
      slide.background = { color: bg };
      if (s.layout === 'cover' || idx === 0) {
        slide.addText(s.title || data.title || 'Презентация', {
          x: 0.8, y: 1.8, w: 8.4, h: 1.5,
          fontSize: 36, bold: true, color: accent, align: 'center'
        });
        if (s.subtitle) {
          slide.addText(s.subtitle, {
            x: 1.0, y: 3.4, w: 8.0, h: 1.0,
            fontSize: 18, color: fg, align: 'center'
          });
        }
      } else {
        slide.addText(s.title || ('Слайд ' + (idx + 1)), {
          x: 0.6, y: 0.4, w: 8.8, h: 0.8,
          fontSize: 26, bold: true, color: accent
        });
        var bullets = (s.bullets || []).map(function (b) {
          return { text: b, options: { bullet: true, breakLine: true, fontSize: 18, color: fg, paraSpaceAfter: 10 } };
        });
        if (bullets.length) {
          slide.addText(bullets, { x: 0.7, y: 1.4, w: s.image_base64 ? 4.8 : 8.6, h: 3.8, valign: 'top' });
        }
        if (s.image_base64) {
          slide.addImage({ data: s.image_base64, x: 5.7, y: 1.4, w: 3.7, h: 3.6, sizing: { type: 'contain', w: 3.7, h: 3.6 } });
        }
      }
      if (s.notes) slide.addNotes(s.notes);
    });

    var safeName = (data.title || 'presentation').replace(/[^\wа-яА-ЯёЁ0-9_-]+/g, '_') + '.pptx';
    if (window.AndroidAgent && typeof window.AndroidAgent.saveAndOpenPptx === 'function') {
      var base64 = await pres.write({ outputType: 'base64' });
      window.AndroidAgent.saveAndOpenPptx(safeName, base64);
    } else {
      await pres.writeFile({ fileName: safeName });
    }
  }

  function openPresentationOverlay(data, key) {
    var current = 0;
    var bg = (data.theme && data.theme.bg) || '#0F172A';
    var fg = (data.theme && data.theme.text) || '#F8FAFC';
    var accent = (data.theme && data.theme.accent) || '#38BDF8';

    (data.slides || []).forEach(function (s) {
      if (s && s.image_query && !s.image_base64) {
        resolveSlideImage(s, function () {
          if (data.slides[current] === s && document.getElementById('ai-agent-overlay')) {
            renderSlide();
          }
        });
      }
    });

    var shell = createOverlayShell('📊 ' + (data.title || 'Презентация'), accent);
    shell.body.style.background = 'transparent';
    shell.body.style.border = 'none';
    shell.body.style.padding = '0';

    var card = makeEl(
      'div',
      'width:100%;min-height:240px;aspect-ratio:16/9;background:' + bg + ';color:' + fg + ';border-radius:16px;padding:clamp(16px,3.5vw,38px);box-sizing:border-box;display:flex;flex-direction:column;justify-content:center;border:1px solid rgba(255,255,255,0.14);overflow-y:auto;'
    );
    var notesBox = makeEl(
      'div',
      'margin-top:10px;padding:10px 14px;border-radius:10px;background:#1E293B;color:#CBD5E1;font-size:13px;line-height:1.4;display:none;'
    );
    shell.body.append(card, notesBox);

    var counter = makeEl('span', 'color:#94A3B8;align-self:center;font-size:14px;min-width:64px;text-align:center;', '');
    var prevBtn = makeBtn('← Назад', '', function () { if (current > 0) { current--; renderSlide(); } });
    var nextBtn = makeBtn('Вперёд →', '', function () { if (current < data.slides.length - 1) { current++; renderSlide(); } });
    var dlBtn = makeBtn('⬇ Открыть / Скачать .PPTX', 'background:' + accent + ';color:#0F172A;', function () { exportPptx(data); });

    function buildPhotoWidget(s) {
      if (s.image_base64) {
        var img = document.createElement('img');
        img.src = s.image_base64;
        img.alt = s.image_query || s.title || 'Slide photo';
        img.style.cssText = 'width:100%;max-height:190px;object-fit:cover;border-radius:10px;border:1px solid rgba(255,255,255,0.14);display:block;';
        return img;
      }
      if (s.image_query) {
        var placeholder = makeEl(
          'div',
          'width:100%;height:120px;border-radius:10px;background:rgba(255,255,255,0.06);border:1px dashed rgba(255,255,255,0.2);display:flex;align-items:center;justify-content:center;font-size:12px;color:#94A3B8;padding:8px;box-sizing:border-box;text-align:center;',
          'Загрузка фото: ' + s.image_query + '…'
        );
        resolveSlideImage(s, function (url) {
          if (data.slides[current] === s && document.getElementById('ai-agent-overlay')) {
            if (url) renderSlide();
            else placeholder.style.display = 'none';
          }
        });
        return placeholder;
      }
      return null;
    }

    function renderSlide() {
      var s = data.slides[current] || {};
      var isCover = s.layout === 'cover' || current === 0;
      var hasPhoto = !!(s.image_base64 || s.image_query);
      card.textContent = '';

      if (isCover) {
        card.style.textAlign = hasPhoto ? 'left' : 'center';
        var coverWrap = hasPhoto
          ? makeEl('div', 'display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:14px;align-items:center;width:100%;')
          : card;
        var coverText = hasPhoto ? makeEl('div', '') : coverWrap;
        coverText.appendChild(makeEl('div', 'font-size:clamp(20px,3.8vw,38px);font-weight:800;color:' + accent + ';margin-bottom:12px;', s.title || data.title || ''));
        if (s.subtitle) {
          coverText.appendChild(makeEl('div', 'font-size:clamp(13px,2vw,20px);opacity:0.86;', s.subtitle));
        }
        if (hasPhoto) {
          coverWrap.appendChild(coverText);
          var coverPhoto = buildPhotoWidget(s);
          if (coverPhoto) coverWrap.appendChild(coverPhoto);
          card.appendChild(coverWrap);
        }
      } else {
        card.style.textAlign = 'left';
        card.appendChild(makeEl('div', 'font-size:clamp(17px,2.8vw,28px);font-weight:700;color:' + accent + ';margin-bottom:12px;', s.title || ('Слайд ' + (current + 1))));

        var bodyHost = hasPhoto
          ? makeEl('div', 'display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:14px;align-items:start;width:100%;')
          : card;
        var textSlot = hasPhoto ? makeEl('div', '') : bodyHost;

        if ((s.left && s.left.length) || (s.right && s.right.length)) {
          var cols = makeEl('div', 'display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:14px;');
          [s.left || [], s.right || []].forEach(function (colItems) {
            var ul = makeEl('ul', 'margin:0;padding-left:20px;');
            colItems.forEach(function (b) {
              ul.appendChild(makeEl('li', 'margin-bottom:8px;font-size:clamp(13px,1.8vw,18px);line-height:1.38;', b));
            });
            cols.appendChild(ul);
          });
          textSlot.appendChild(cols);
        } else {
          var ul2 = makeEl('ul', 'margin:0;padding-left:20px;');
          (s.bullets || []).forEach(function (b) {
            ul2.appendChild(makeEl('li', 'margin-bottom:8px;font-size:clamp(13px,1.9vw,19px);line-height:1.38;', b));
          });
          textSlot.appendChild(ul2);
        }

        if (hasPhoto) {
          bodyHost.appendChild(textSlot);
          var slidePhoto = buildPhotoWidget(s);
          if (slidePhoto) bodyHost.appendChild(slidePhoto);
          card.appendChild(bodyHost);
        }
      }

      if (s.notes) {
        notesBox.style.display = 'block';
        notesBox.textContent = 'Заметки спикера: ' + s.notes;
      } else {
        notesBox.style.display = 'none';
      }
      counter.textContent = (current + 1) + ' / ' + data.slides.length;
    }

    shell.footer.append(prevBtn, counter, nextBtn, dlBtn);
    renderSlide();
    registerDockPill(key, '📊 Слайды (' + data.slides.length + ')', accent, '#0F172A', function () {
      openPresentationOverlay(data, key);
    });
  }

  // =========================================================================
  // 2. EXCEL / TABLES (.XLSX + .CSV)
  // =========================================================================
  function getSheets(data) {
    if (Array.isArray(data.sheets) && data.sheets.length > 0) return data.sheets;
    return [{
      name: data.title || 'Лист 1',
      columns: data.columns || data.headers || [],
      rows: data.rows || []
    }];
  }

  function openExcelOverlay(data, key) {
    var sheets = getSheets(data);
    var activeIdx = 0;
    var filterText = '';
    var shell = createOverlayShell('📈 ' + (data.title || 'Таблица Excel'), '#34D399');

    var topControls = makeEl('div', 'display:flex;gap:8px;flex-wrap:wrap;margin-bottom:12px;align-items:center;');
    var tabsRow = makeEl('div', 'display:flex;gap:6px;flex-wrap:wrap;flex:1;');
    var searchInput = document.createElement('input');
    searchInput.type = 'search';
    searchInput.placeholder = 'Фильтр по строкам…';
    searchInput.style.cssText = 'padding:8px 12px;border-radius:8px;border:1px solid rgba(255,255,255,0.16);background:#1E293B;color:#F8FAFC;font-size:13px;min-width:160px;';
    searchInput.oninput = function () {
      filterText = (searchInput.value || '').toLowerCase().trim();
      renderTable();
    };
    topControls.append(tabsRow, searchInput);

    var tableWrap = makeEl('div', 'overflow-x:auto;border:1px solid rgba(255,255,255,0.1);border-radius:10px;');
    var statsLine = makeEl('div', 'margin-top:8px;font-size:12px;color:#94A3B8;', '');
    shell.body.append(topControls, tableWrap, statsLine);

    function renderTabs() {
      tabsRow.textContent = '';
      sheets.forEach(function (sh, idx) {
        var active = idx === activeIdx;
        var tab = makeBtn(
          sh.name || ('Лист ' + (idx + 1)),
          active ? 'background:#10B981;color:#022C22;min-height:34px;padding:6px 12px;' : 'background:#1E293B;color:#CBD5E1;min-height:34px;padding:6px 12px;',
          function () { activeIdx = idx; renderTabs(); renderTable(); }
        );
        tabsRow.appendChild(tab);
      });
    }

    function renderTable() {
      tableWrap.textContent = '';
      var sh = sheets[activeIdx] || { columns: [], rows: [] };
      var cols = sh.columns || sh.headers || [];
      var rows = sh.rows || [];
      var filtered = !filterText ? rows : rows.filter(function (r) {
        return Array.isArray(r) && r.some(function (c) {
          return String(c == null ? '' : c).toLowerCase().indexOf(filterText) !== -1;
        });
      });

      var table = makeEl('table', 'width:100%;border-collapse:collapse;font-size:13px;text-align:left;');
      if (cols.length) {
        var thead = document.createElement('thead');
        var tr = document.createElement('tr');
        cols.forEach(function (c) {
          tr.appendChild(makeEl('th', 'padding:10px 12px;background:#1E293B;color:#34D399;font-weight:700;border-bottom:1px solid rgba(255,255,255,0.12);white-space:nowrap;', c));
        });
        thead.appendChild(tr);
        table.appendChild(thead);
      }

      var tbody = document.createElement('tbody');
      filtered.forEach(function (row, rIdx) {
        var tr = makeEl('tr', rIdx % 2 === 1 ? 'background:rgba(255,255,255,0.03);' : '');
        (Array.isArray(row) ? row : [row]).forEach(function (cell) {
          var txt = cell == null ? '' : String(cell);
          var isFormula = txt.charAt(0) === '=';
          tr.appendChild(makeEl('td', 'padding:8px 12px;border-bottom:1px solid rgba(255,255,255,0.06);color:' + (isFormula ? '#FBBF24' : '#E2E8F0') + ';', txt));
        });
        tbody.appendChild(tr);
      });
      table.appendChild(tbody);
      tableWrap.appendChild(table);
      statsLine.textContent = 'Показано строк: ' + filtered.length + ' из ' + rows.length + ' · Листов: ' + sheets.length;
    }

    var xlsxBtn = makeBtn('⬇ Открыть / Скачать .XLSX', 'background:#34D399;color:#022C22;', function () {
      if (window.AndroidAgent && typeof window.AndroidAgent.exportExcelJson === 'function') {
        window.AndroidAgent.exportExcelJson(JSON.stringify(data));
      }
    });
    var csvBtn = makeBtn('⬇ Скачать .CSV', 'background:#1E293B;color:#F8FAFC;', function () {
      if (window.AndroidAgent && typeof window.AndroidAgent.exportCsvJson === 'function') {
        window.AndroidAgent.exportCsvJson(JSON.stringify(data));
      }
    });

    shell.footer.append(xlsxBtn, csvBtn);
    renderTabs();
    renderTable();
    registerDockPill(key, '📈 Excel (' + sheets.length + ')', '#34D399', '#022C22', function () {
      openExcelOverlay(data, key);
    });
  }

  // =========================================================================
  // 3. WORD / DOCUMENTS (.DOCX)
  // =========================================================================
  function openWordOverlay(data, key) {
    var shell = createOverlayShell('📝 ' + (data.title || 'Документ Word'), '#60A5FA');
    var page = makeEl('div', 'background:#F8FAFC;color:#0F172A;border-radius:12px;padding:20px;line-height:1.55;font-size:15px;');
    page.appendChild(makeEl('div', 'font-size:22px;font-weight:800;color:#0F172A;margin-bottom:6px;', data.title || 'Документ'));
    if (data.subtitle) {
      page.appendChild(makeEl('div', 'font-size:14px;color:#475569;margin-bottom:16px;', data.subtitle));
    }

    function renderSection(sec) {
      if (!sec) return;
      var heading = sec.heading || sec.title;
      if (heading) {
        var lvl = sec.level || 1;
        var sz = lvl === 1 ? '18px' : (lvl === 2 ? '16px' : '15px');
        page.appendChild(makeEl('div', 'font-size:' + sz + ';font-weight:700;color:#0369A1;margin:16px 0 8px;', heading));
      }
      if (sec.text) {
        String(sec.text).split('\n').forEach(function (line) {
          if (line.trim()) page.appendChild(makeEl('p', 'margin:0 0 10px;', line.trim()));
        });
      }
      (sec.paragraphs || []).forEach(function (p) {
        page.appendChild(makeEl('p', 'margin:0 0 10px;', p));
      });
      var bullets = sec.bullets || sec.items;
      if (Array.isArray(bullets) && bullets.length) {
        var ul = makeEl('ul', 'margin:0 0 12px;padding-left:22px;');
        bullets.forEach(function (b) { ul.appendChild(makeEl('li', 'margin-bottom:6px;', b)); });
        page.appendChild(ul);
      }
      if (sec.callout) {
        page.appendChild(makeEl('div', 'margin:12px 0;padding:10px 14px;border-left:4px solid #2563EB;background:#EFF6FF;color:#1E3A8A;border-radius:6px;', sec.callout));
      }
      if (sec.table) {
        var tbl = makeEl('table', 'width:100%;border-collapse:collapse;margin:12px 0;font-size:13px;');
        var headers = sec.table.headers || sec.table.columns || [];
        if (headers.length) {
          var trH = document.createElement('tr');
          headers.forEach(function (h) {
            trH.appendChild(makeEl('th', 'padding:8px;background:#1E293B;color:#fff;text-align:left;border:1px solid #CBD5E1;', h));
          });
          tbl.appendChild(trH);
        }
        (sec.table.rows || []).forEach(function (r) {
          var tr = document.createElement('tr');
          (Array.isArray(r) ? r : [r]).forEach(function (c) {
            tr.appendChild(makeEl('td', 'padding:7px 8px;border:1px solid #CBD5E1;', c == null ? '' : String(c)));
          });
          tbl.appendChild(tr);
        });
        page.appendChild(tbl);
      }
    }

    (data.sections || data.blocks || []).forEach(function (item) {
      if (typeof item === 'string') page.appendChild(makeEl('p', 'margin:0 0 10px;', item));
      else renderSection(item);
    });
    (data.paragraphs || []).forEach(function (p) {
      page.appendChild(makeEl('p', 'margin:0 0 10px;', p));
    });
    if (data.content) {
      String(data.content).split('\n\n').forEach(function (p) {
        page.appendChild(makeEl('p', 'margin:0 0 10px;', p.trim()));
      });
    }

    shell.body.appendChild(page);
    var docxBtn = makeBtn('⬇ Открыть / Скачать .DOCX', 'background:#60A5FA;color:#0F172A;', function () {
      if (window.AndroidAgent && typeof window.AndroidAgent.exportWordJson === 'function') {
        window.AndroidAgent.exportWordJson(JSON.stringify(data));
      }
    });
    shell.footer.appendChild(docxBtn);
    registerDockPill(key, '📝 Word (.docx)', '#60A5FA', '#0F172A', function () {
      openWordOverlay(data, key);
    });
  }

  // =========================================================================
  // 4. CALENDAR (.ICS)
  // =========================================================================
  function openCalendarOverlay(data, key) {
    var events = data.events || [];
    var shell = createOverlayShell('📅 ' + (data.title || 'Календарь событий'), '#FBBF24');

    events.forEach(function (ev, idx) {
      var card = makeEl('div', 'padding:12px 14px;border-radius:12px;background:#1E293B;border-left:4px solid #FBBF24;margin-bottom:10px;');
      card.appendChild(makeEl('div', 'font-size:15px;font-weight:700;color:#F8FAFC;margin-bottom:4px;', ev.title || ev.summary || ('Событие ' + (idx + 1))));
      var when = [ev.start || ev.date || '', ev.end ? '→ ' + ev.end : ''].filter(Boolean).join(' ');
      if (when) card.appendChild(makeEl('div', 'font-size:13px;color:#FBBF24;margin-bottom:4px;', '🕒 ' + when));
      if (ev.location) card.appendChild(makeEl('div', 'font-size:13px;color:#94A3B8;margin-bottom:4px;', '📍 ' + ev.location));
      if (ev.description) card.appendChild(makeEl('div', 'font-size:13px;color:#CBD5E1;', ev.description));
      shell.body.appendChild(card);
    });

    var icsBtn = makeBtn('⬇ Добавить в Календарь (.ICS)', 'background:#FBBF24;color:#451A03;', function () {
      if (window.AndroidAgent && typeof window.AndroidAgent.exportCalendarJson === 'function') {
        window.AndroidAgent.exportCalendarJson(JSON.stringify(data));
      }
    });
    shell.footer.appendChild(icsBtn);
    registerDockPill(key, '📅 Календарь (' + events.length + ')', '#FBBF24', '#451A03', function () {
      openCalendarOverlay(data, key);
    });
  }

  // =========================================================================
  // 5. TASKS / CHECKLIST (.MD)
  // =========================================================================
  function openTasksOverlay(data, key) {
    var rawItems = data.items || data.tasks || [];
    if (!data.__stateItems) {
      data.__stateItems = rawItems.map(function (it) {
        return typeof it === 'string'
          ? { text: it, done: false, category: '', priority: '' }
          : { text: it.text || it.title || '', done: !!it.done, category: it.category || '', priority: it.priority || '' };
      });
    }
    var items = data.__stateItems;
    var shell = createOverlayShell('✅ ' + (data.title || 'Чек-лист задач'), '#A78BFA');
    var progressLabel = makeEl('div', 'font-size:13px;color:#CBD5E1;margin-bottom:8px;', '');
    var barBg = makeEl('div', 'width:100%;height:8px;background:#1E293B;border-radius:999px;overflow:hidden;margin-bottom:14px;');
    var barFill = makeEl('div', 'height:100%;background:#A78BFA;transition:width 0.2s ease;width:0%;');
    barBg.appendChild(barFill);
    var listEl = makeEl('div', 'display:flex;flex-direction:column;gap:8px;');
    shell.body.append(progressLabel, barBg, listEl);

    function refresh() {
      var doneCount = items.filter(function (i) { return i.done; }).length;
      var pct = items.length ? Math.round((doneCount * 100) / items.length) : 0;
      progressLabel.textContent = 'Выполнено: ' + doneCount + ' из ' + items.length + ' (' + pct + '%)';
      barFill.style.width = pct + '%';
      registerDockPill(key, '✅ Задачи (' + doneCount + '/' + items.length + ')', '#A78BFA', '#1E1B4B', function () {
        openTasksOverlay(data, key);
      });

      listEl.textContent = '';
      items.forEach(function (it) {
        var row = makeEl(
          'div',
          'display:flex;align-items:flex-start;gap:10px;padding:10px 12px;border-radius:10px;background:#1E293B;cursor:pointer;'
        );
        var cb = makeEl(
          'div',
          'width:20px;height:20px;border-radius:6px;flex-shrink:0;display:flex;align-items:center;justify-content:center;font-size:13px;font-weight:800;' +
            (it.done ? 'background:#A78BFA;color:#1E1B4B;' : 'border:2px solid #64748B;'),
          it.done ? '✓' : ''
        );
        var txtCol = makeEl('div', 'flex:1;');
        txtCol.appendChild(makeEl('div', 'font-size:14px;' + (it.done ? 'text-decoration:line-through;opacity:0.6;' : ''), it.text));
        var meta = [it.category, it.priority].filter(Boolean).join(' · ');
        if (meta) txtCol.appendChild(makeEl('div', 'font-size:11px;color:#94A3B8;margin-top:2px;', meta));
        row.onclick = function () { it.done = !it.done; refresh(); };
        row.append(cb, txtCol);
        listEl.appendChild(row);
      });
    }

    var mdBtn = makeBtn('⬇ Экспорт в .MD', 'background:#A78BFA;color:#1E1B4B;', function () {
      if (window.AndroidAgent && typeof window.AndroidAgent.exportTasksMarkdownJson === 'function') {
        window.AndroidAgent.exportTasksMarkdownJson(JSON.stringify({ title: data.title, items: items }));
      }
    });
    shell.footer.appendChild(mdBtn);
    refresh();
  }

  // =========================================================================
  // 6. MINDMAP / TREE DIAGRAM (.SVG)
  // =========================================================================
  function buildMindmapSvg(data) {
    var rootLabel = data.root || data.title || 'Идея';
    var branches = data.branches || data.children || [];
    var leaves = [];
    branches.forEach(function (b, bIdx) {
      var bLabel = typeof b === 'string' ? b : (b.title || b.label || ('Ветка ' + (bIdx + 1)));
      var ch = (typeof b === 'object' && Array.isArray(b.children || b.items)) ? (b.children || b.items) : [];
      if (ch.length === 0) {
        leaves.push({ branch: bLabel, child: null, branchIdx: bIdx });
      } else {
        ch.forEach(function (c, cIdx) {
          leaves.push({ branch: cIdx === 0 ? bLabel : null, branchName: bLabel, child: typeof c === 'string' ? c : (c.title || c.label || ''), branchIdx: bIdx });
        });
      }
    });
    var rowCount = Math.max(leaves.length, 1);
    var width = 920;
    var height = Math.max(360, rowCount * 48 + 60);
    var ns = 'http://www.w3.org/2000/svg';
    var svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('xmlns', ns);
    svg.setAttribute('viewBox', '0 0 ' + width + ' ' + height);
    svg.setAttribute('width', String(width));
    svg.setAttribute('height', String(height));
    svg.style.cssText = 'width:100%;height:auto;background:#0F172A;border-radius:12px;';

    var palette = ['#38BDF8', '#34D399', '#FBBF24', '#F472B6', '#A78BFA', '#FB923C'];
    var rootX = 120;
    var rootY = height / 2;

    var branchYMap = {};
    var branchCounts = {};
    leaves.forEach(function (lf, idx) {
      var y = 40 + idx * ((height - 80) / Math.max(rowCount - 1, 1));
      if (rowCount === 1) y = height / 2;
      lf.y = y;
      branchYMap[lf.branchIdx] = (branchYMap[lf.branchIdx] || 0) + y;
      branchCounts[lf.branchIdx] = (branchCounts[lf.branchIdx] || 0) + 1;
    });

    function svgNode(tag, attrs, text) {
      var el = document.createElementNS(ns, tag);
      Object.keys(attrs).forEach(function (k) { el.setAttribute(k, String(attrs[k])); });
      if (text !== undefined) el.textContent = String(text);
      return el;
    }

    function clipText(s, maxLen) {
      var str = String(s || '');
      return str.length > maxLen ? str.slice(0, maxLen - 1) + '…' : str;
    }

    var drawnBranches = new Set();
    leaves.forEach(function (lf) {
      var color = palette[lf.branchIdx % palette.length];
      var by = branchYMap[lf.branchIdx] / branchCounts[lf.branchIdx];
      var bx = 430;
      if (!drawnBranches.has(lf.branchIdx)) {
        drawnBranches.add(lf.branchIdx);
        svg.appendChild(svgNode('path', {
          d: 'M ' + (rootX + 80) + ' ' + rootY + ' C 260 ' + rootY + ', 260 ' + by + ', ' + (bx - 90) + ' ' + by,
          fill: 'none', stroke: color, 'stroke-width': 2.5, opacity: 0.85
        }));
        svg.appendChild(svgNode('rect', {
          x: bx - 90, y: by - 18, width: 190, height: 36, rx: 10, fill: '#1E293B', stroke: color, 'stroke-width': 1.8
        }));
        svg.appendChild(svgNode('text', {
          x: bx + 5, y: by + 5, fill: '#F8FAFC', 'font-size': 13, 'font-weight': '700', 'text-anchor': 'middle', 'font-family': 'sans-serif'
        }, clipText(lf.branch || lf.branchName || '', 24)));
      }
      if (lf.child) {
        var cx = 750;
        svg.appendChild(svgNode('path', {
          d: 'M ' + (bx + 100) + ' ' + by + ' C 590 ' + by + ', 590 ' + lf.y + ', ' + (cx - 125) + ' ' + lf.y,
          fill: 'none', stroke: color, 'stroke-width': 1.6, opacity: 0.65
        }));
        svg.appendChild(svgNode('rect', {
          x: cx - 125, y: lf.y - 16, width: 255, height: 32, rx: 8, fill: '#1E293B', stroke: 'rgba(255,255,255,0.16)', 'stroke-width': 1
        }));
        svg.appendChild(svgNode('text', {
          x: cx + 2, y: lf.y + 4, fill: '#E2E8F0', 'font-size': 12, 'text-anchor': 'middle', 'font-family': 'sans-serif'
        }, clipText(lf.child, 32)));
      }
    });

    svg.appendChild(svgNode('rect', {
      x: rootX - 95, y: rootY - 24, width: 175, height: 48, rx: 14, fill: '#0EA5E9'
    }));
    svg.appendChild(svgNode('text', {
      x: rootX - 7, y: rootY + 5, fill: '#082F49', 'font-size': 14, 'font-weight': '800', 'text-anchor': 'middle', 'font-family': 'sans-serif'
    }, clipText(rootLabel, 20)));

    return svg;
  }

  function openMindmapOverlay(data, key) {
    var shell = createOverlayShell('🧠 ' + (data.title || data.root || 'Карта мыслей'), '#F472B6');
    var svg = buildMindmapSvg(data);
    shell.body.appendChild(svg);

    var svgBtn = makeBtn('⬇ Открыть / Скачать .SVG', 'background:#F472B6;color:#500724;', function () {
      var xml = new XMLSerializer().serializeToString(svg);
      var name = ((data.title || data.root || 'mindmap').replace(/[^\wа-яА-ЯёЁ0-9_-]+/g, '_')) + '.svg';
      if (window.AndroidAgent && typeof window.AndroidAgent.saveAndOpenSvg === 'function') {
        window.AndroidAgent.saveAndOpenSvg(name, xml);
      }
    });
    shell.footer.appendChild(svgBtn);
    registerDockPill(key, '🧠 Карта мыслей', '#F472B6', '#500724', function () {
      openMindmapOverlay(data, key);
    });
  }

  // =========================================================================
  // 7. FLASHCARDS / QUIZ TRAINER
  // =========================================================================
  function openCardsOverlay(data, key) {
    var items = data.cards || data.questions || [];
    if (!items.length) return;
    var idx = 0;
    var flipped = false;
    var known = 0;
    var answeredChoice = null;
    var shell = createOverlayShell('🃏 ' + (data.title || 'Карточки / Квиз'), '#FB923C');

    var scoreEl = makeEl('div', 'font-size:13px;color:#94A3B8;margin-bottom:10px;text-align:center;', '');
    var cardBox = makeEl('div', 'min-height:190px;padding:22px;border-radius:14px;background:#1E293B;border:1px solid rgba(255,255,255,0.14);display:flex;flex-direction:column;justify-content:center;align-items:center;text-align:center;cursor:pointer;');
    var optionsWrap = makeEl('div', 'display:flex;flex-direction:column;gap:8px;margin-top:12px;width:100%;');
    shell.body.append(scoreEl, cardBox, optionsWrap);

    function renderCard() {
      var item = items[idx] || {};
      var isQuiz = Array.isArray(item.options) && item.options.length > 0;
      scoreEl.textContent = 'Карточка ' + (idx + 1) + ' из ' + items.length + ' · Верно/Знаю: ' + known;
      cardBox.textContent = '';
      optionsWrap.textContent = '';

      if (isQuiz) {
        cardBox.style.cursor = 'default';
        cardBox.onclick = null;
        cardBox.appendChild(makeEl('div', 'font-size:12px;color:#FB923C;font-weight:700;margin-bottom:8px;', 'ВОПРОС'));
        cardBox.appendChild(makeEl('div', 'font-size:17px;font-weight:700;line-height:1.4;', item.question || item.front || ''));

        item.options.forEach(function (opt, oIdx) {
          var isSelected = answeredChoice === oIdx;
          var isCorrect = (typeof item.answer === 'number') ? (oIdx === item.answer) : (opt === item.answer);
          var bg = '#1E293B';
          if (answeredChoice !== null) {
            if (isCorrect) bg = '#065F46';
            else if (isSelected) bg = '#7F1D1D';
          }
          var optBtn = makeBtn(opt, 'width:100%;text-align:left;background:' + bg + ';border:1px solid rgba(255,255,255,0.12);', function () {
            if (answeredChoice !== null) return;
            answeredChoice = oIdx;
            if (isCorrect) known++;
            renderCard();
          });
          optionsWrap.appendChild(optBtn);
        });
        if (answeredChoice !== null && item.explanation) {
          optionsWrap.appendChild(makeEl('div', 'padding:10px;border-radius:8px;background:rgba(251,146,60,0.12);color:#FDBA74;font-size:13px;', item.explanation));
        }
      } else {
        cardBox.style.cursor = 'pointer';
        cardBox.appendChild(makeEl('div', 'font-size:12px;color:#FB923C;font-weight:700;margin-bottom:10px;', flipped ? 'ОТВЕТ (нажмите, чтобы перевернуть)' : 'ВОПРОС (нажмите, чтобы перевернуть)'));
        cardBox.appendChild(makeEl('div', 'font-size:18px;font-weight:700;line-height:1.45;', flipped ? (item.back || item.answer || '') : (item.front || item.question || '')));
        cardBox.onclick = function () { flipped = !flipped; renderCard(); };
      }
    }

    var prevBtn = makeBtn('← Пред.', '', function () { if (idx > 0) { idx--; flipped = false; answeredChoice = null; renderCard(); } });
    var knowBtn = makeBtn('✓ Знаю', 'background:#10B981;color:#022C22;', function () {
      known++;
      if (idx < items.length - 1) idx++;
      flipped = false; answeredChoice = null; renderCard();
    });
    var nextBtn = makeBtn('След. →', 'background:#FB923C;color:#431407;', function () {
      if (idx < items.length - 1) { idx++; flipped = false; answeredChoice = null; renderCard(); }
    });

    shell.footer.append(prevBtn, knowBtn, nextBtn);
    renderCard();
    registerDockPill(key, '🃏 Карточки (' + items.length + ')', '#FB923C', '#431407', function () {
      openCardsOverlay(data, key);
    });
  }

  // =========================================================================
  // SCANNER
  // =========================================================================
  var MODULES = [
    {
      id: 'slides',
      regex: /\[\[SLIDES_START\]\]\s*(\{[\s\S]*?\})\s*\[\[SLIDES_END\]\]/g,
      validate: function (d) { return d && Array.isArray(d.slides) && d.slides.length > 0; },
      open: openPresentationOverlay,
      pill: function (d) { return '📊 Слайды (' + d.slides.length + ')'; },
      bg: '#38BDF8', fg: '#0F172A'
    },
    {
      id: 'excel',
      regex: /\[\[(?:EXCEL|XLSX|SHEET)_START\]\]\s*(\{[\s\S]*?\})\s*\[\[(?:EXCEL|XLSX|SHEET)_END\]\]/g,
      validate: function (d) { return d && (Array.isArray(d.sheets) || Array.isArray(d.rows) || Array.isArray(d.columns)); },
      open: openExcelOverlay,
      pill: function (d) { return '📈 Excel (' + getSheets(d).length + ')'; },
      bg: '#34D399', fg: '#022C22'
    },
    {
      id: 'word',
      regex: /\[\[(?:WORD|DOC|DOCX)_START\]\]\s*(\{[\s\S]*?\})\s*\[\[(?:WORD|DOC|DOCX)_END\]\]/g,
      validate: function (d) { return d && (Array.isArray(d.sections) || Array.isArray(d.blocks) || Array.isArray(d.paragraphs) || typeof d.content === 'string'); },
      open: openWordOverlay,
      pill: function () { return '📝 Word (.docx)'; },
      bg: '#60A5FA', fg: '#0F172A'
    },
    {
      id: 'calendar',
      regex: /\[\[(?:CALENDAR|ICS)_START\]\]\s*(\{[\s\S]*?\})\s*\[\[(?:CALENDAR|ICS)_END\]\]/g,
      validate: function (d) { return d && Array.isArray(d.events) && d.events.length > 0; },
      open: openCalendarOverlay,
      pill: function (d) { return '📅 Календарь (' + d.events.length + ')'; },
      bg: '#FBBF24', fg: '#451A03'
    },
    {
      id: 'tasks',
      regex: /\[\[(?:TASKS|CHECKLIST)_START\]\]\s*(\{[\s\S]*?\})\s*\[\[(?:TASKS|CHECKLIST)_END\]\]/g,
      validate: function (d) { return d && ((Array.isArray(d.items) && d.items.length > 0) || (Array.isArray(d.tasks) && d.tasks.length > 0)); },
      open: openTasksOverlay,
      pill: function (d) { var n = (d.items || d.tasks || []).length; return '✅ Задачи (' + n + ')'; },
      bg: '#A78BFA', fg: '#1E1B4B'
    },
    {
      id: 'mindmap',
      regex: /\[\[(?:MINDMAP|DIAGRAM)_START\]\]\s*(\{[\s\S]*?\})\s*\[\[(?:MINDMAP|DIAGRAM)_END\]\]/g,
      validate: function (d) { return d && (Array.isArray(d.branches) || Array.isArray(d.children)); },
      open: openMindmapOverlay,
      pill: function () { return '🧠 Карта мыслей'; },
      bg: '#F472B6', fg: '#500724'
    },
    {
      id: 'cards',
      regex: /\[\[(?:CARDS|QUIZ)_START\]\]\s*(\{[\s\S]*?\})\s*\[\[(?:CARDS|QUIZ)_END\]\]/g,
      validate: function (d) { return d && ((Array.isArray(d.cards) && d.cards.length > 0) || (Array.isArray(d.questions) && d.questions.length > 0)); },
      open: openCardsOverlay,
      pill: function (d) { var n = (d.cards || d.questions || []).length; return '🃏 Карточки (' + n + ')'; },
      bg: '#FB923C', fg: '#431407'
    }
  ];

  function handleRouteChangeIfNeeded() {
    var routeKey = location.origin + location.pathname + location.search;
    if (routeKey !== lastRouteKey) {
      lastRouteKey = routeKey;
      processed.clear();
      clearDockAndOverlay();
      rearmDelayed(1500);
    }
  }

  function scanAllModules() {
    handleRouteChangeIfNeeded();
    if (!window.__studioAgentModulesEnabled || !document.body || !isAllowedAgentRoute()) {
      clearDockAndOverlay();
      return;
    }
    var text = document.body.innerText || '';
    var hasMarkers = text.indexOf('_START]]') !== -1;
    var dock = document.getElementById('ai-agent-dock');

    if (!hasMarkers) {
      if (dock) clearDockAndOverlay();
      return;
    }

    var latestToOpen = null;
    var presentModIds = new Set();

    MODULES.forEach(function (mod) {
      mod.regex.lastIndex = 0;
      var match;
      var lastValid = null;
      while ((match = mod.regex.exec(text)) !== null) {
        var rawJson = (match[1] || '').trim();
        try {
          var data = JSON.parse(rawJson);
          if (mod.validate(data)) {
            lastValid = { sig: mod.id + ':' + rawJson, data: data, key: mod.id };
          }
        } catch (e) {}
      }
      if (lastValid) {
        presentModIds.add(mod.id);
        var isNew = !processed.has(lastValid.sig);
        if (isNew) {
          processed.add(lastValid.sig);
          activeSigs.set(mod.id, lastValid);
          registerDockPill(lastValid.key, mod.pill(lastValid.data), mod.bg, mod.fg, (function (m, item) {
            return function () { m.open(item.data, item.key); };
          })(mod, lastValid));
          if (armed) {
            latestToOpen = { mod: mod, item: lastValid };
          }
        }
      }
    });

    // Remove pills whose tags are no longer present in the current page/chat
    Array.from(activeSigs.keys()).forEach(function (modId) {
      if (!presentModIds.has(modId)) {
        activeSigs.delete(modId);
        var staleBtn = document.getElementById('ai-dock-pill-' + modId);
        if (staleBtn) staleBtn.remove();
      }
    });
    dock = document.getElementById('ai-agent-dock');
    if (dock && dock.children.length === 0) {
      dock.remove();
    }

    if (latestToOpen) {
      latestToOpen.mod.open(latestToOpen.item.data, latestToOpen.item.key);
    }
  }

  function hookSpaNavigation() {
    ['pushState', 'replaceState'].forEach(function (fn) {
      var orig = history[fn];
      if (typeof orig === 'function') {
        history[fn] = function () {
          var res = orig.apply(this, arguments);
          setTimeout(scanAllModules, 120);
          return res;
        };
      }
    });
    window.addEventListener('popstate', function () {
      setTimeout(scanAllModules, 120);
    });
  }
  hookSpaNavigation();

  function startObserver() {
    if (!document.body) return;
    var observer = new MutationObserver(function () {
      clearTimeout(checkTimer);
      checkTimer = setTimeout(scanAllModules, 650);
    });
    observer.observe(document.body, { childList: true, subtree: true, characterData: true });
    scanAllModules();
  }

  if (document.body) {
    startObserver();
  } else {
    document.addEventListener('DOMContentLoaded', startObserver, { once: true });
  }
})();
"""
