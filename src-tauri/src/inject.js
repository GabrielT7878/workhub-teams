// Injetado em toda página carregada na webview (inclusive Teams e Outlook).
// Adiciona um menu flutuante para alternar entre os serviços e envia links
// externos (fora da Microsoft) para o navegador do sistema.
(function () {
  "use strict";
  if (window.top !== window) return;
  if (window.__workhubInjected) return;
  window.__workhubInjected = true;

  // Rede de segurança: se um service worker antigo do Teams quebrar a abertura da página
  // (net::ERR_FAILED ou "Unsupported Browser" vindo do cache dele), remove o service
  // worker e o cache e volta ao Teams. O Teams registra um novo, que o app já trata
  // (MainActivity refaz as requisições de página dele com o user-agent de desktop).
  var TEAMS_HOST = /(^|\.)teams\.(microsoft\.com|cloud\.microsoft)$/;
  var RESET_MARK = "#workhub-reset";

  function resetTeamsServiceWorker() {
    var last = 0;
    try { last = parseInt(localStorage.getItem("workhub-sw-reset") || "0", 10); } catch (e) {}
    if (Date.now() - last < 60000) return; // evita laço de recargas
    try { localStorage.setItem("workhub-sw-reset", String(Date.now())); } catch (e) {}
    Promise.all([
      navigator.serviceWorker ? navigator.serviceWorker.getRegistrations().then(function (regs) {
        return Promise.all(regs.map(function (r) { return r.unregister(); }));
      }) : null,
      window.caches ? caches.keys().then(function (keys) {
        return Promise.all(keys.map(function (k) { return caches.delete(k); }));
      }) : null,
    ]).catch(function () {}).then(function () { location.replace(location.origin + "/"); });
  }

  if (TEAMS_HOST.test(location.hostname)) {
    if (location.hash === RESET_MARK) resetTeamsServiceWorker();
    // Página "navegador não suportado" que ficou no cache do service worker.
    document.addEventListener("DOMContentLoaded", function () {
      if (/Unsupported Browser/i.test(document.title)) resetTeamsServiceWorker();
    });
  }

  // Página de erro do Chromium ao abrir o Teams: tenta a recuperação acima.
  if (location.protocol === "chrome-error:") {
    document.addEventListener("DOMContentLoaded", function () {
      var m = (document.body && document.body.innerText || "").match(/https:\/\/(teams\.(?:cloud\.microsoft|microsoft\.com))\//);
      if (m) location.replace("https://" + m[1] + "/v2/unsupported-browser" + RESET_MARK);
    });
    return;
  }

  var HOME = "__HOME_URL__";
  var host = location.hostname;
  var isLocal = host === "tauri.localhost" || host === "localhost" || location.protocol === "tauri:";

  var SERVICES = [
    { id: "teams", label: "Teams", url: "https://teams.cloud.microsoft/", color: "#5b5fc7" },
    { id: "mail", label: "E-mail", url: "https://outlook.cloud.microsoft/mail/", color: "#0f6cbd" },
    { id: "calendar", label: "Agenda", url: "https://outlook.cloud.microsoft/calendar/", color: "#0f6cbd" },
  ];

  // Domínios que ficam dentro do app (login, Teams, Outlook, SharePoint...).
  var INTERNAL = [
    "microsoft.com", "microsoftonline.com", "office.com", "office.net", "office365.com",
    "cloud.microsoft", "live.com", "outlook.com", "sharepoint.com", "skype.com",
    "msauth.net", "msftauth.net", "msauthimages.net", "windows.net", "microsoft365.com",
  ];
  // Redirecionadores da Microsoft que sempre levam para fora.
  var FORCE_EXTERNAL = ["safelinks.protection.outlook.com", "statics.teams.cdn.office.net"];

  function matches(hostname, list) {
    for (var i = 0; i < list.length; i++) {
      var d = list[i];
      if (hostname === d || hostname.slice(-(d.length + 1)) === "." + d) return true;
    }
    return false;
  }

  function isExternal(raw) {
    var u;
    try { u = new URL(raw, location.href); } catch (e) { return false; }
    if (u.protocol === "mailto:" || u.protocol === "tel:") return true;
    if (u.protocol !== "http:" && u.protocol !== "https:") return false;
    if (matches(u.hostname, FORCE_EXTERNAL)) return true;
    return !matches(u.hostname, INTERNAL) && u.hostname !== "tauri.localhost";
  }

  function openExternal(raw) {
    var url = new URL(raw, location.href).href;
    var internals = window.__TAURI_INTERNALS__;
    if (internals && internals.invoke) {
      internals.invoke("plugin:opener|open_url", { url: url }).catch(function () {
        location.assign(url);
      });
      return true;
    }
    return false;
  }

  if (!isLocal) {
    // Cliques em links externos -> navegador do sistema.
    document.addEventListener("click", function (ev) {
      var a = ev.target && ev.target.closest ? ev.target.closest("a[href]") : null;
      if (!a) return;
      var href = a.getAttribute("href");
      if (!href || href.charAt(0) === "#") return;
      if (isExternal(a.href) && openExternal(a.href)) {
        ev.preventDefault();
        ev.stopImmediatePropagation();
      }
    }, true);

    // window.open: externo -> navegador; interno -> mesma janela.
    var origOpen = window.open;
    window.open = function (url) {
      if (url && isExternal(url) && openExternal(url)) return null;
      return origOpen.apply(window, arguments);
    };
  }

  if (isLocal) return;

  // ---------- Menu flutuante ----------
  function current() {
    if (/teams\./.test(host) || host === "teams.cloud.microsoft") return "teams";
    if (/outlook\./.test(host)) return location.pathname.indexOf("/calendar") === 0 ? "calendar" : "mail";
    return "";
  }

  function build() {
    var hostEl = document.createElement("workhub-nav");
    hostEl.style.cssText = "all:initial;position:fixed;z-index:2147483647;left:0;top:0;width:0;height:0;";
    var root = hostEl.attachShadow({ mode: "closed" });
    var savedTop = 55;
    try { savedTop = parseFloat(localStorage.getItem("workhub-top") || "55"); } catch (_) {}

    // Sem innerHTML: o Teams exige Trusted Types e bloquearia (e quebraria a inicialização).
    var style = document.createElement("style");
    style.textContent =
      ':host{all:initial}' +
      '.tab{position:fixed;left:0;width:22px;height:56px;border-radius:0 12px 12px 0;background:rgba(32,31,30,.55);' +
      'display:flex;align-items:center;justify-content:center;color:#fff;font:600 14px system-ui,sans-serif;' +
      'touch-action:none;-webkit-tap-highlight-color:transparent;box-shadow:0 1px 4px rgba(0,0,0,.3);user-select:none}' +
      '.menu{position:fixed;left:8px;display:none;flex-direction:column;gap:6px;padding:8px;border-radius:14px;' +
      'background:#fff;box-shadow:0 8px 28px rgba(0,0,0,.28);font:500 15px system-ui,sans-serif;min-width:150px}' +
      '.menu.open{display:flex}' +
      'button{all:unset;display:flex;align-items:center;gap:10px;padding:10px 12px;border-radius:10px;color:#242424;cursor:pointer}' +
      'button:active{background:#f0f0f0}' +
      'button.active{background:#ebf3fc;font-weight:700}' +
      '.dot{width:10px;height:10px;border-radius:50%}' +
      'hr{border:0;border-top:1px solid #e5e5e5;margin:2px 0;width:100%}';
    var tabEl = document.createElement("div");
    tabEl.className = "tab";
    tabEl.textContent = "\u22EE";
    var menuEl = document.createElement("div");
    menuEl.className = "menu";
    root.appendChild(style);
    root.appendChild(tabEl);
    root.appendChild(menuEl);

    var tab = root.querySelector(".tab");
    var menu = root.querySelector(".menu");

    function place(pct) {
      pct = Math.min(90, Math.max(8, pct));
      tab.style.top = "calc(" + pct + "vh - 28px)";
      menu.style.top = "calc(" + Math.min(pct, 60) + "vh - 28px)";
      return pct;
    }
    var top = place(savedTop);

    function item(label, color, onClick, active) {
      var b = document.createElement("button");
      if (active) b.className = "active";
      if (color) {
        var dot = document.createElement("span");
        dot.className = "dot";
        dot.style.background = color;
        b.appendChild(dot);
      }
      b.appendChild(document.createTextNode(label));
      b.addEventListener("click", function (e) { e.stopPropagation(); menu.classList.remove("open"); onClick(); });
      menu.appendChild(b);
    }
    var cur = current();
    SERVICES.forEach(function (s) {
      item(s.label, s.color, function () { location.href = s.url; }, s.id === cur);
    });
    menu.appendChild(document.createElement("hr"));
    item("Recarregar", "", function () { location.reload(); });
    item("Início", "", function () { location.href = HOME + "?home=1"; });

    // Toque abre/fecha; arrastar move a aba na vertical.
    var startY = 0, startTop = 0, moved = false;
    tab.addEventListener("pointerdown", function (e) {
      startY = e.clientY; startTop = top; moved = false;
      tab.setPointerCapture(e.pointerId);
    });
    tab.addEventListener("pointermove", function (e) {
      if (!tab.hasPointerCapture(e.pointerId)) return;
      var dy = e.clientY - startY;
      if (Math.abs(dy) > 6) moved = true;
      if (moved) top = place(startTop + (dy / window.innerHeight) * 100);
    });
    tab.addEventListener("pointerup", function (e) {
      tab.releasePointerCapture(e.pointerId);
      if (moved) {
        try { localStorage.setItem("workhub-top", String(top)); } catch (_) {}
        place(top);
      } else {
        menu.classList.toggle("open");
      }
    });
    document.addEventListener("pointerdown", function (e) {
      if (e.target !== hostEl) menu.classList.remove("open");
    }, true);

    return hostEl;
  }

  // Nunca deixa um erro deste script escapar para a página (o Teams trata erros não
  // capturados durante a inicialização como falha crítica).
  var nav, failed = false;
  function mount() {
    if (failed || !document.documentElement) return;
    try {
      if (!nav) nav = build();
      if (!nav.isConnected) document.documentElement.appendChild(nav);
    } catch (e) {
      failed = true;
    }
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", mount);
  } else {
    mount();
  }
  // SPAs às vezes reescrevem o documento; garante que o menu continue lá.
  setInterval(mount, 2000);
})();
